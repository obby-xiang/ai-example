package com.example.configmgr.ai.run;

import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.SessionExpiredException;
import com.example.configmgr.common.SessionPurgedException;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.context.ContextCompactor;
import com.example.configmgr.ai.context.ContextEstimator;
import com.example.configmgr.ai.context.ContextState;
import com.example.configmgr.ai.context.MemoryWindow;
import com.example.configmgr.ai.context.SystemMessages;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.form.HostFormParkFailedException;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.gate.HostLaunchFinalFact;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.ToolTargetResolver;
import com.example.configmgr.ai.observe.AiTrace;
import com.example.configmgr.ai.memory.MemoryTurn;
import com.example.configmgr.ai.memory.MemoryWindowSnapshot;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RunMemoryMerge;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.session.SessionPurgeGuard;
import com.example.configmgr.ai.slot.TaskSlotResolver.TaskLookup;
import com.example.configmgr.ai.tenant.LocalRunKey;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.NoSuchMessageException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 续跑服务（S4.2 §2 {@code run/ResumeService}，SM-04「重启续跑全链路」的本体）。
 *
 * <h2>硬规范②：必须重建完整历史</h2>
 * 重建的输入一律是 {@link RunSnapshot#getMessageJson()}（模型当时真正看到的那串消息：
 * system ×2 + user + 历轮 {@code assistant(tool_calls)}/{@code tool}），再加上
 * <b>挂起那一轮</b>的 {@code assistant(tool_calls)}（取自快照 in-flight + 待决条目的 id/type/name/arguments）
 * 与按同一顺序拼出的 {@code ToolResponseMessage}。绝不复用官方循环自己那份"只有 assistant+tool"的续跑请求。
 *
 * <h2>补执行恰好一次</h2>
 * 逐条目结算（{@link SpToolCallingManager#resolvePending}）：
 * <ul>
 * <li>台账里已有该 {@code toolCallId} → 复用结果，不再执行（跨进程防重放）；</li>
 * <li>{@code APPROVED 且 executed=false}（SP-02 E2 的"已放行未执行"窗口，例如放行后进程死亡）
 * → 本次<b>补执行</b>，认领与台账都记在新实例名下；</li>
 * <li>{@code executed=true} → 说明上一实例已完成，直接复用其 {@code resultText}；</li>
 * <li>其余系统结论（{@code TIMEOUT/FRONTEND_RESULT}、入参被安全闸拒绝的
 * {@code REJECTED_ARGUMENTS}、越 scope 的 {@code BLOCKED}）→ 以"未执行/已回灌"语义回填，<b>不执行</b>；</li>
 * <li>本批 in-flight 条目若为用户取消（{@code FRONTEND_CANCELLED}）或拒绝（{@code REJECTED}），
 * 在重建前统一取消当前 run，不重建工具、不驱动模型。</li>
 * </ul>
 *
 * <h2>准入与互斥</h2>
 * <ul>
 * <li>状态 {@code DONE} → {@code ALREADY_DONE}（重复续跑不发模型请求，幂等）；</li>
 * <li>状态 {@code RUNNING} → 409（无进程在跑却停在 RUNNING = 僵尸轮，见已知边界）；</li>
 * <li>仍有 {@code PENDING} 的<b>外部</b>挂起项（确认门/前端工具）→ 409 {@code PENDING_UNRESOLVED}，
 * 不改任何状态、不发模型请求；</li>
 * <li><b>续跑权租约</b>：{@code ai:lease:run:{<tenantId>:<userId>}:run:<runId>} 的持有者
 * 才是本轮的续跑主人。自抢重载由本类取租（抢不到 ⇒ {@code LEASE_HELD_ELSEWHERE}）；带租约重载
 * 只校验归属（调用方就是持有者）—— 见 {@link #resume(String, boolean, LeaseService.Lease)}。
 * 进程内 {@code resuming} 表保留：同进程并发续跑仍然只有一个能进（{@code IN_PROGRESS}）。</li>
 * <li><b>写权限权威判定</b>（续租 fencing 收口批）：入口先问
 * {@link RunStore#runLeaseAuthority(String)}。{@code LOST}（确定丢租）/ {@code UNAVAILABLE}
 * （设施不可确认）⇒ 只读、<b>不写 RUNNING、不压缩、不派发</b> —— 否则会跑一轮"答得出、存不下"
 * 的幽灵续跑（写口已按同一判据拒绝）。只有 {@code HELD}（fence 写）与 {@code NEVER_HELD}
 * （无租约语义且设施正常）才推进。</li>
 * <li><b>会话门</b>（park 批）：三处入口（本类 / 启动扫描 / 死卡兜底）都汇入本类，在写 RUNNING
 * <b>之前</b>按一次性 token acquire；取不到 ⇒ {@code SESSION_BUSY}，派发执行器零调用。</li>
 * <li><b>SYSTEM 恢复</b>（续跑保 system 批）：重建历史后先把 SYSTEM 归位/重建（{@link #restoreSystem}），
 * 窗口与压缩只处理非 SYSTEM 部分。</li>
 * </ul>
 */
@Slf4j
@Service
public class ResumeService {

    /**
     * 续跑原因（日志面口径，{@code turn_start.resumeReason}）：启动扫描（快照 SUSPENDED）。
     */
    public static final String RESUME_STARTUP = "startup";

    /**
     * 续跑原因：运维/用户显式调 {@code POST /api/ai/runs/{runId}/resume}。
     */
    public static final String RESUME_MANUAL = "manual";

    /**
     * 续跑原因：启动/扫描期接管"状态仍 RUNNING 但已超龄"的死卡（僵尸轮）。
     */
    public static final String RESUME_DEADCARD = "deadcard";

    /**
     * 续跑原因：其余续跑入口（决策回灌、挂起重挂、调试直驱）—— "未标注原因"的兜底口径。
     */
    public static final String RESUME_REATTACH = "reattach";

    /**
     * 续跑异常的<b>用户面</b>短句（白名单）。
     *
     * <p>原异常消息（上游 body / 客户端栈里带出的内部信息）只进日志；SSE {@code error} 帧、
     * 快照/界面能看到的只有这一句。与 {@code ResilientChatService} 的 {@code AI_RESUME_FAILED}
     * 白名单原文一致（同一码同一句，不另造第二套文案）。
     */
    public static final String AI_RESUME_FAILED_MESSAGE = "续跑失败，请重试。";

    /**
     * en 白名单兜底（{@code messages_en} 缺失时仍不裸露原文）。
     */
    public static final String AI_RESUME_FAILED_MESSAGE_EN = "Could not resume the previous response. Please try again.";

    /**
     * {@code PROVIDER_GONE} 的用户面短句：与 409 响应体的 {@code message} 同一句，
     * 终帧 {@code code=AI_PROVIDER_GONE} 的文案也取它（一处文案，两处出口）。
     */
    public static final String PROVIDER_GONE_MESSAGE = "该轮使用的模型端点已被删除或停用，无法按原模型续跑；请重新发送一轮。";

    /**
     * en 白名单兜底（{@code messages_en} 缺失时仍不裸露内部信息）。
     */
    public static final String PROVIDER_GONE_MESSAGE_EN = "The model endpoint this turn used has been removed or disabled, "
            + "so it cannot be resumed with the same model. Please send a new message.";

    /**
     * {@code SESSION_BUSY} 的用户面短句（按记录语言选中文/en）。
     */
    private static final String SESSION_BUSY_MESSAGE_ZH = "该会话当前有另一轮在跑（park 期间用户又发起了一轮）；"
            + "本轮决策已落库，稍后自动重试续跑。";

    private static final String SESSION_BUSY_MESSAGE_EN = "Another turn is running in this session (a new turn was started while "
            + "this one was waiting); this turn's decision has been saved and will be retried automatically.";

    private static final String HOST_EXPORT_SUCCESS_REPLY_ZH = "导出作业已提交，进度请在当前页面查看。";

    private static final String HOST_PRECHECK_SUCCESS_REPLY_ZH = "预检作业已提交，结果请在当前页面查看。";

    private static final String HOST_EXPORT_SUCCESS_REPLY_EN = "The export job has been submitted. Check the current page for progress.";

    private static final String HOST_PRECHECK_SUCCESS_REPLY_EN = "The precheck job has been submitted. Check the current page for results.";

    /**
     * 接管改判"<b>重挂租约</b>"的 body 键（{@code true} = 本次没有新起驱动）。
     *
     * <p>含义：本进程仍登记着这一轮的驱动方（{@code isDriving=true}）且本次已抢到租约 —— 同实例两个驱动方
     * 共享同一份进程内租约视图，新起驱动会让旧驱动的写照样放行（双驱动），"拒绝+还租"又会把它围栏在外
     * 且无人驱动。故本次把租约<b>重挂给旧驱动续租</b>，调用方（{@link #resumeWithReason}）据此
     * <b>不得</b> {@code releaseRunLease}，改为 {@code markDriving(lease, 旧驱动存活判据)}。
     */
    public static final String LEASE_REARMED_KEY = "leaseRearmed";

    private final RunStore store;

    private final RunRegistry registry;

    private final MessageJsonCodec codec;

    private final ResilientChatService chatService;

    private final SpToolCallingManager toolCallingManager;

    private final ThreadPoolTaskExecutor suspendExecutor;

    private final AiProperties properties;

    private final CancellationRegistry cancellations;

    /**
     * T2：重建历史的 {@code role:tool} 也要过同一份模型侧上限（口径与首轮一致，不因续跑而变）。
     */
    private final ToolResultLimiter limiter;

    /**
     * 上下文压缩统一入口。
     *
     * <p><b>字段注入</b>：压缩器是可选旁路能力，不进入生产构造器。
     * 未注入时续跑不压缩（"未装配"而不是"永远压不动"）。
     */
    @Autowired(required = false)
    private ContextCompactor contextCompactor;

    /**
     * 用户展示历史（B2）：续跑是"同会话运行中升级/重启"的另一条入口，必须在压缩/窗口之前
     * 用快照历史补一次 baseline，避免 transcript 缺失时刷新只剩本轮。
     */
    @Autowired(required = false)
    private ConversationTranscriptStore transcript;

    @Autowired(required = false)
    private SessionPurgeGuard sessionPurgeGuard;

    /**
     * 模型配置快照（{@code PROVIDER_GONE} 判据）。
     *
     * <p>同为<b>字段注入</b>：配置快照是可选依赖，不进入生产构造器。
     * 未注入时不做 provider 存在性判定（"没有配置设施"→ 走默认口径）。
     */
    @Autowired(required = false)
    private AiConfigService aiConfigService;

    /**
     * 同 sessionId 单值门（人工等待 park 批）。
     *
     * <p>park 时首轮任务结束，{@code AiController} 的 finally 会释放会话门 —— 停等期间门是空的；
     * 恢复方（本类）必须<b>重新 acquire</b>，否则"用户在停等期间又发了一轮"会与本轮并发。
     * 抢不到（被另一轮占着）⇒ {@link Outcome#SESSION_BUSY}，由派发方有界重派发，绝不静默丢决策。
     *
     * <p>字段注入而非构造器参数：会话门是可选依赖，不进入生产构造器。
     */
    @Autowired(required = false)
    private SessionGate sessionGate;

    /**
     * 按当前项目运行上下文语言提供用户面白名单文案（I-5）；Locale 只在 MessageSource 查询边界转换。
     *
     * <p>字段注入与既有可选依赖同姿态（不进入生产构造器）。未注入时，
     * en 回落 {@link #AI_RESUME_FAILED_MESSAGE_EN}，仍不暴露异常原文。
     */
    @Autowired(required = false)
    private MessageSource messageSource;

    /**
     * 批间运行上下文刷新器（多步工作流批的续跑侧入口）。
     *
     * <p>为什么续跑侧必须有它：生产 {@code app.ai.park.enabled=true} 时 {@code create_task} /
     * {@code navigate_to} 都在 {@code SpToolCallingManager} 执行循环的
     * <b>唯一刷新点之前</b>挂起，刷新一次都跑不到 —— 续跑随后拿"请求边界"的旧 {@link AiContext}
     * 构造下一跳，导出能力永远不披露。字段注入保持生产构造器不变；
     * 缺席时不刷新，但会留一条 WARN。
     */
    @Autowired(required = false)
    private RunContextRefresher contextRefresher;

    /**
     * 可选注入（生产装配同一个刷新器；轻装配面不注入 = 不刷新）。
     */
    @Autowired(required = false)
    public void setContextRefresher(RunContextRefresher refresher) {
        this.contextRefresher = refresher;
    }

    /**
     * 任务槽位解析器（可选）：续跑交棒前按<b>最新</b>上下文重算 {@code extra[taskSlots]} ——
     * 挂起期用户在向导里改了步骤/勾选后，旧槽位不得继续把模型引回旧选择（显式空仍是权威空）。
     *
     * <p>字段注入保持生产构造器不变；未注入时只跳过重算（旧槽位原样保留）。
     */
    private com.example.configmgr.ai.slot.TaskSlotResolver taskSlotResolver;

    /**
     * 可选注入（槽位重算；缺席 = 不重算）。
     */
    @Autowired(required = false)
    public void setTaskSlotResolver(com.example.configmgr.ai.slot.TaskSlotResolver resolver) {
        this.taskSlotResolver = resolver;
    }

    /**
     * 宿主确定性定义选择表单（新建任务 → 停在选择步骤 → 配置未知 ⇒ 宿主自己挂起平铺多选）。
     *
     * <p>为什么挂在续跑侧：{@code navigate_to} 是前端工具，生产 {@code park=true} 时它在首轮的
     * 等待处就结束了执行，真正的结算与"下一跳上下文"都在本类 —— 于是"新任务已到选择步骤"之后、
     * 模型再次被问之前的<b>唯一</b>确定点就在这里（既不改前端，也不新增中断路径）。
     * 判据按任务状态而非导航瞬时成功（前端导航超时不再挡住表单）。
     *
     * <p>字段注入与既有可选依赖同姿态（不进入生产构造器）；缺席 = 不挂起。
     */
    private com.example.configmgr.ai.form.DefinitionSelectionForm definitionSelectionForm;

    /**
     * 可选注入（缺席 = 不生成宿主表单，模型侧既有路径不变）。
     */
    @Autowired(required = false)
    public void setDefinitionSelectionForm(com.example.configmgr.ai.form.DefinitionSelectionForm form) {
        this.definitionSelectionForm = form;
    }

    @Autowired(required = false)
    private com.example.configmgr.ai.form.ExportStartForm exportStartForm;

    /**
     * 宿主导入配置选择卡（UPLOAD 步骤的 generative_form + SELECT_DEFINITIONS）。
     */
    @Autowired(required = false)
    private com.example.configmgr.ai.form.ImportDefinitionSelectionForm importDefinitionSelectionForm;

    /**
     * 宿主导入准备卡（UPLOAD 步骤的 KIND_CONFIRM start_precheck）。
     */
    @Autowired(required = false)
    private com.example.configmgr.ai.form.ImportPrepareForm importPrepareForm;

    @Autowired(required = false)
    public void setImportDefinitionSelectionForm(
            com.example.configmgr.ai.form.ImportDefinitionSelectionForm importDefinitionSelectionForm) {
        this.importDefinitionSelectionForm = importDefinitionSelectionForm;
    }

    @Autowired(required = false)
    public void setImportPrepareForm(com.example.configmgr.ai.form.ImportPrepareForm importPrepareForm) {
        this.importPrepareForm = importPrepareForm;
    }

    /**
     * 进程内续跑互斥（同进程并发续跑的唯一闸；租约管的是跨实例）。
     *
     * <p>键 = <b>身份 + runId</b>（{@link LocalRunKey}）：runId 不是跨身份唯一定性，A 在续跑 X 时
     * B 的同名轮次必须能照常续跑（否则 B 会被永久报成 {@code IN_PROGRESS}）。缺身份直接失败，
     * 不伪造默认身份。键在入口定一次、全程沿用（交棒任务与 finally 都用那把键摘除）。
     */
    private final Map<String, Boolean> resuming = new ConcurrentHashMap<>();

    public ResumeService(RunStore store, RunRegistry registry, MessageJsonCodec codec, ResilientChatService chatService,
                         SpToolCallingManager toolCallingManager, @Qualifier("aiRunExecutor") ThreadPoolTaskExecutor suspendExecutor,
                         AiProperties properties, CancellationRegistry cancellations, ToolResultLimiter limiter) {
        this.store = store;
        this.registry = registry;
        this.codec = codec;
        this.chatService = chatService;
        this.toolCallingManager = toolCallingManager;
        this.suspendExecutor = suspendExecutor;
        this.properties = properties;
        this.cancellations = cancellations;
        this.limiter = limiter;
    }

    public enum Outcome {

        ACCEPTED, NOT_FOUND, ALREADY_DONE, ALREADY_RUNNING, PENDING_UNRESOLVED, IN_PROGRESS, POOL_SATURATED,
        ALREADY_CANCELLED,

        /**
         * C2：取消状态读不出来（Redis 故障/退避）。续跑是"开始执行"的副作用入口，按 fail-closed
         * 拒绝，但必须是 typed 结局（对外 503），不能再以 RuntimeException 穿透。
         */
        CANCEL_STATE_UNKNOWN,

        /**
         * C2：待决条目本体读不出来（不是"没有未决"）；续跑是副作用入口，按未知拒绝。
         */
        STATE_UNKNOWN,

        /**
         * 本轮的续跑权租约在<b>别的实例</b>手里（或调用方给的租约已过期）。
         *
         * <p>它不是错误：说明那一轮已经有主（在等卡 / 在驱动 / 正在收尾），本实例什么都不该做。
         * 对外统一 409（{@code AiController#resume} 的 switch）。
         */
        LEASE_HELD_ELSEWHERE,

        /**
         * 快照里的 provider 已不可用（删除/停用/密钥不可解/模型已不在 allowlist）。
         *
         * <p>它不是"没找到"（轮次还在），也不是 503：这一轮<b>没法按原样</b>继续 —— 换模型续跑会让
         * 历史与 {@code done.model} 说谎，故对外 409 + 稳定码 {@code PROVIDER_GONE}。
         */
        PROVIDER_GONE,

        /**
         * 人工等待 park 批：同一会话当前有<b>另一轮</b>在跑（park 停等期间用户又发了一轮）。
         *
         * <p>决策已经落库、回执帧已发 —— 只差"驱动权"。本结局表示<b>本拍不驱动</b>（不得并发同会话两轮），
         * 由派发方按 {@code app.ai.park.max-dispatch-retries} <b>有界重派发</b>；
         * 对 HTTP 面是 409（{@code SESSION_BUSY}，与"会话已有一轮"同一语义）。
         */
        SESSION_BUSY;

        /**
         * 该结局下，<b>自抢租约的调用方</b>是否可以归还租约（<b>归还白名单</b>，默认不还）。
         *
         * <h2>判据</h2>
         * 调用方已经通过 {@code created} 证明了一件事：<b>抢租那一刻全集群没有人持有这一轮的租约</b>
         * （否则它只会是重入命中、{@code created=false}，那条路径根本不还租）。所以"还有别人在管"只可能
         * 来自<b>本进程内后到的并发调用方</b> —— 而那种情形下本线程的结局必然是
         * {@link #IN_PROGRESS}（{@code resuming} 互斥被占）。
         *
         * <ul>
         * <li>{@link #IN_PROGRESS}：<b>本进程已有胜方在跑</b>，它用的是<b>同一 token</b> ——
         *     还租就是删它的续跑权（创建者输掉互斥时，"创建者"身份不等于"可以删"）⇒ <b>不还</b>；</li>
         * <li>{@link #LEASE_HELD_ELSEWHERE}：租约在别人手里（本方法只可能是 verifyHeld 判丢后返回它）⇒ 更不该碰；</li>
         * <li>{@link #NOT_FOUND} / {@link #ALREADY_DONE} / {@link #ALREADY_CANCELLED}：轮不存在或已收尾，
         *     没有任何执行者 ⇒ 还；</li>
         * <li>{@link #ALREADY_RUNNING} / {@link #PENDING_UNRESOLVED}：快照停在 RUNNING（僵尸轮）或
         *     外部卡未决 —— {@code created=true} 已说明<b>现在没有别的实例在驱动/等待</b>，
         *     这批租约没有接管者 ⇒ 还（否则要白等一个 TTL，启动扫描/重试才拿得回来）；</li>
         * <li>{@link #POOL_SATURATED}：池饱和 = 派发失败 = 无人接管（与 {@code ConfirmGate} 的
         *     {@code EXECUTOR_SATURATED} 必须还租同一条红线）⇒ 还；</li>
         * <li>{@link #ACCEPTED}：调用方把租约<b>交续租调度器</b>（不是"还"）⇒ 本方法返回 false。</li>
         * </ul>
         *
         * <p>白名单（默认不还）而不是黑名单：将来新增结局时，默认落在"不还"一侧 —— 漏还是一个 TTL 的
         * 可用性问题，错还是一次双驱动/丢 fencing 的正确性问题。
         */
        @JsonIgnore
        public boolean isLeaseReleasable() {
            return this == NOT_FOUND || this == ALREADY_DONE || this == ALREADY_CANCELLED
                    || this == ALREADY_RUNNING || this == PENDING_UNRESOLVED || this == POOL_SATURATED
                    || this == PROVIDER_GONE || this == CANCEL_STATE_UNKNOWN || this == STATE_UNKNOWN
                    // park 批：会话被别的轮占着 ⇒ 本拍没有驱动者，租约还给派发方（重试时再抢）
                    || this == SESSION_BUSY;
        }

    }

    public record ResumeResult(Outcome outcome, Map<String, Object> body) {
    }

    /**
     * <b>取消收尾窄入口</b>（{@link #cancelConfirmed(String)}）的三态以上结局。
     *
     * <p>与 {@link Outcome} 分开：那条枚举是"续跑/驱动"的用户面结局（HTTP 状态码映射在
     * {@code AiController} 的 switch 上）。本枚举只服务"已确认取消的收尾"，多出来的
     * {@link #PERSIST_DENIED} / {@link #UNAVAILABLE} 的含义是"这拍没落定，稍后再来"，
     * 绝不能混进续跑结局表（否则一次抖动会被对外报成终局）。
     */
    public enum CancelFinalize {

        /**
         * 本次把终态与终帧补齐（取消事实成立，收尾已落定）。
         */
        FINALIZED,

        /**
         * 终态轮次无可收尾：<b>DONE/FAILED</b> 直接判终态（绝不改写）；<b>CANCELLED</b> 仅在
         * 终帧已归档时幂等跳过（归档里没有终帧 ⇒ 仍需补齐）。
         *
         * <p><b>DONE/FAILED 也走这里</b>：延迟交棒绝不能把已经完成的轮次改写成 CANCELLED
         * （{@code RunStore#save} 只查租约写权限、不查原状态）。
         */
        ALREADY_TERMINAL,

        /**
         * 取消事实此刻不成立（{@code ai:cancel} 看不到）而快照仍非终态：<b>不可知</b>，
         * 交棒按有界重试处理；<b>绝不</b>因此驱动这一轮（不重建、不发起模型/工具）。
         */
        CANCEL_FACT_UNCONFIRMED,

        /**
         * 取消状态读不出来（Redis 故障/退避）：这拍不推进，交给有界重试。
         */
        CANCEL_UNKNOWN,

        /**
         * 轮不存在（已删除）：没有可收尾的对象。
         */
        NO_RUN,

        /**
         * 续跑租约在别的实例手里（或已过期）：不抢、不覆盖。
         */
        LEASE_HELD_ELSEWHERE,

        /**
         * 租约设施不可用：无法取得写权限，这拍不写。
         */
        UNAVAILABLE,

        /**
         * 本进程已有续跑/取消收尾在推进这一轮（{@code resuming} 互斥被占）：这拍不并发，稍后重试。
         */
        IN_PROGRESS,

        /**
         * 同 sessionId 的单值门被另一轮占着：这拍不推进，稍后重试。
         */
        SESSION_BUSY,

        /**
         * 收尾跑了但终帧仍未归档（写门仍拒写/读不可知）：等恢复后重试。
         */
        PERSIST_DENIED;

    }

    /**
     * 当前身份的轮次列表页（<b>有界分页</b>：单页默认 {@code RunStore.RUN_LIST_PAGE_SIZE}，
     * 最多 {@code RunStore.RUN_LIST_PAGE_MAX}），逐条投影也只处理这一页。
     *
     * <p>返回值携带 store 侧生成的 {@code offset/limit/nextOffset/complete}：调用方必须原样使用
     * {@code nextOffset} 续页（不能按 {@code items.size()} 推算——死成员对账失败时死成员会留在索引里
     * 但不产生列表项，条目数会小于推进量）。恢复扫描另走到期索引的有界页。
     * 成员自带记录身份，每条投影都在对应 {@link RunContextScope} 内构造，不扫描租户或其它身份的数据。
     *
     * @param offset 从 0 开始的页偏移
     * @param limit  单页条数（非正取默认值，超过硬上限按上限截断）
     */
    public RunPage listRuns(long offset, int limit) {
        TenantUser current = RequestContextUtils.require();
        RunStore.RunListPage page = this.store.runListPage(current.tenantId(), current.userId(), offset, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RunStore.RunListEntry entry : page.entries()) {
            appendDiscovered(items, seen, entry.runId(), current.tenantId(), current.userId(), false, 0L, null);
        }
        return new RunPage(items, page.offset(), page.limit(), page.nextOffset(), page.complete());
    }

    /**
     * 当前身份的一页轮次列表（REST 契约：{@code items} + 权威分页游标）。
     *
     * <p>{@code offset/nextOffset} 是项目统一的十进制字符串 JSON（{@code long} 全局序列化规则）；
     * {@code limit} 与 {@code complete} 分别是数字与布尔。调用方只能依据 {@code nextOffset/complete}
     * 续页，不得按 {@code items.size()} 猜测（对账失败时条目数可能小于推进量）。
     *
     * @param items      本页轮次投影（可能因死成员无快照而少于 store 侧读取区间）
     * @param offset     本次读取的生效起点
     * @param limit      本次读取的生效页大小
     * @param nextOffset 下一页起点（{@code complete=false} 时有效）
     * @param complete   索引已到末尾
     */
    public record RunPage(@JsonProperty("items") List<Map<String, Object>> items,
                          @JsonProperty("offset") long offset, @JsonProperty("limit") int limit,
                          @JsonProperty("nextOffset") long nextOffset, @JsonProperty("complete") boolean complete) {

        public RunPage {
            items = List.copyOf(CollectionUtils.emptyIfNull(items));
        }

    }

    /**
     * 恢复发现只读到期的轻量候选；默认页也保持有界。
     */
    public List<Map<String, Object>> listRunsForRecovery() {
        return listRunsForRecovery(64);
    }

    public List<Map<String, Object>> listRunsForRecovery(int limit) {
        this.store.reconcileRecoveryIndexThrottled();
        return discoverRecoveryRuns(limit);
    }

    /**
     * 从指定 score + member 之后取一页，避免只在前 256 个候选内轮转。
     */
    public List<Map<String, Object>> listRunsForRecoveryAfter(int limit, long afterDueAtMs, String afterMember) {
        this.store.reconcileRecoveryIndexThrottled();
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RunStore.RecoveryCandidate candidate : this.store.recoveryDueRecordsAfter(System.currentTimeMillis(),
                afterDueAtMs, afterMember, limit)) {
            RunKeyScope.IndexRef ref = candidate.ref();
            appendDiscovered(out, seen, ref.runId(), ref.tenantId(), ref.userId(), true, candidate.dueAtMs(),
                    candidate.recoveryMember());
        }
        return out;
    }

    private List<Map<String, Object>> discoverRecoveryRuns(int recoveryLimit) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RunStore.RecoveryCandidate candidate : this.store.recoveryDueRecords(System.currentTimeMillis(),
                recoveryLimit)) {
            RunKeyScope.IndexRef ref = candidate.ref();
            appendDiscovered(out, seen, ref.runId(), ref.tenantId(), ref.userId(), true, candidate.dueAtMs(),
                    candidate.recoveryMember());
        }
        return out;
    }

    /**
     * 单条发现在<b>该条记录身份</b>的作用域内构造；同一复合键只出现一次。
     *
     * <p>恢复发现的每条候选逐条隔离：非法快照或读取异常只生成一条带原始 {@code recoveryMember} 与
     * {@code dueAtMs} 的 skipped 项，不中止本页其余候选，也不重建/默认身份。
     */
    private void appendDiscovered(List<Map<String, Object>> out, Set<String> seen, String runId, long tenantId,
                                  long userId, boolean recovery, long expectedDueAtMs, String recoveryMember) {
        if (!seen.add(tenantId + "/" + userId + "/" + runId)) {
            return;
        }
        RunSnapshot snapshot;
        try {
            snapshot = this.store.get(runId, tenantId, userId);
        } catch (RuntimeException ex) {
            appendDiscoveryFailure(out, recovery, runId, tenantId, userId, expectedDueAtMs, recoveryMember, ex);
            return;
        }
        if (snapshot == null) {
            if (recovery) {
                out.add(recoverySkippedItem(runId, tenantId, userId, expectedDueAtMs, recoveryMember,
                        "SNAPSHOT_MISSING"));
            }
            return;
        }
        try {
            if (!RunStore.isSnapshotContextValid(snapshot)) {
                throw new IllegalStateException("Run snapshot context is missing or invalid runId=" + runId);
            }
            if (recovery) {
                String versionSkip = conversationVersionSkipCode(snapshot);
                if (versionSkip != null) {
                    out.add(recoverySkippedItem(runId, tenantId, userId, expectedDueAtMs, recoveryMember,
                            versionSkip));
                    return;
                }
            }
            try (RunContextScope.Scope ignored = RunContextScope.open(
                    new TenantUser(snapshot.getTenantId(), snapshot.getUserId()), snapshot.getLanguage())) {
                Optional<RunListItem> item = recovery
                        ? recoveryRun(runId, tenantId, userId, expectedDueAtMs, recoveryMember, snapshot)
                        : listRun(runId, tenantId, userId, snapshot);
                if (item.isPresent()) {
                    out.add(item.get().fields());
                } else if (recovery) {
                    out.add(recoverySkippedItem(runId, tenantId, userId, expectedDueAtMs, recoveryMember,
                            "SNAPSHOT_MISSING"));
                }
            }
        } catch (RuntimeException ex) {
            appendDiscoveryFailure(out, recovery, runId, tenantId, userId, expectedDueAtMs, recoveryMember, ex);
        }
    }

    private void appendDiscoveryFailure(List<Map<String, Object>> out, boolean recovery, String runId,
                                        long tenantId, long userId, long expectedDueAtMs, String recoveryMember,
                                        RuntimeException ex) {
        if (!recovery) {
            throw ex;
        }
        log.warn("recovery discovery skipped one candidate runId={} tenantId={} userId={} dueAtMs={} recoveryMember={}",
                runId, tenantId, userId, expectedDueAtMs, recoveryMember, ex);
        out.add(recoverySkippedItem(runId, tenantId, userId, expectedDueAtMs, recoveryMember,
                discoveryFailureCode(ex)));
    }

    private static String discoveryFailureCode(RuntimeException ex) {
        if (ex instanceof AiStateUnavailableException || !(ex instanceof IllegalStateException)) {
            return "READ_FAILED";
        }
        return "SNAPSHOT_INVALID";
    }

    private static Map<String, Object> recoverySkippedItem(String runId, long tenantId, long userId,
                                                           long dueAtMs, String recoveryMember,
                                                           String discoveryError) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("runId", runId);
        item.put("tenantId", tenantId);
        item.put("userId", userId);
        item.put("dueAtMs", dueAtMs);
        item.put("recoveryMember", recoveryMember);
        item.put("discoveryError", discoveryError);
        return item;
    }

    /**
     * 单条列表项（在<b>该条记录身份</b>的作用域内构造；API 详情投影）。
     */
    private Optional<RunListItem> listRun(String runId, long tenantId, long userId, RunSnapshot snapshot) {
        // C2：续跑入口的清单用非抛读口；guard 读失败时仍能拿到原始条目并按 PENDING 保守处理。
        List<PendingToolCall> pendings = this.store.pendingsLenient(runId);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("runId", runId);
        // 身份随条目交给扫描方：续跑入口据此 useContext（不读快照猜身份、不扫描租户列表）
        item.put("tenantId", snapshot.getTenantId());
        item.put("userId", snapshot.getUserId());
        item.put("sessionId", snapshot.getSessionId());
        item.put("status", snapshot.getStatus());
        item.put("round", snapshot.getRound());
        item.put("messageCount", snapshot.getMessageJson().size());
        item.put("createdBy", snapshot.getCreatedBy());
        item.put("resumedBy", snapshot.getResumedBy());
        item.put("updatedAtMs", snapshot.getUpdatedAtMs());
        item.put("pending", pendings.stream().map(PendingToolCall::asMap).toList());
        item.put("pendingUnresolved", pendingIds(pendings, false));
        item.put("ledgerCounts", this.store.ledgerCounts(runId));
        // 发现态的"可续跑性"判定（启动自动续跑与运维端点共用同一口径）：
        // 取消标志（Redis 为准）> 终态 > 未决外部输入 > 僵尸 RUNNING（超龄）。
        // C2：发现/列表面 UNKNOWN 按"未取消 + 计数继续"（这里只是展示可续跑性，没有副作用）。
        CancellationRegistry.CancelState cancelState = this.cancellations.cancelState(runId);
        boolean cancelled = cancelState == CancellationRegistry.CancelState.CANCELLED;
        if (cancelState == CancellationRegistry.CancelState.UNKNOWN) {
            if (log.isDebugEnabled()) {
                log.debug("discovery: cancel state unknown, continuing as not cancelled runId={}", runId);
            }
        }
        long activeAtMs = activeAtMs(snapshot);
        // SUSPENDED 等人期间没有业务帧，心跳才是"还在等"的证据。
        // 对外展示的 activeAgeMs 按状态取口径：RUNNING = 业务年龄（僵尸判据同源），
        // SUSPENDED = max(业务, 心跳) 的年龄 —— 否则"挂起三天"会被读成"三天没动"。
        long heartbeatAtMs = this.store.lastBeatAtMs(runId);
        long livenessAtMs = RunSnapshot.SUSPENDED.equals(snapshot.getStatus())
                ? Math.max(activeAtMs, heartbeatAtMs) : activeAtMs;
        item.put("activeAtMs", activeAtMs);
        item.put("activeAgeMs", System.currentTimeMillis() - livenessAtMs);
        item.put("lastHeartbeatAtMs", heartbeatAtMs);
        item.put("zombieAgeThresholdMs", this.properties.getResume().getZombieAge().toMillis());
        item.put("cancelled", cancelled);
        item.put("zombieRunning", isZombieRunning(snapshot, activeAtMs));
        item.put("unresolvedExternal", pendingIds(pendings, true));
        return Optional.of(new RunListItem(item));
    }

    /**
     * 统一终帧对账入口（同身份作用域内）：复用写出器的快照 + 归档三态检查与补帧所有权。
     */
    private SseChatEmitter.TerminalReconcileResult reconcileTerminalFrameInScope(String runId, String reason) {
        if (this.registry == null || StringUtils.isBlank(runId)) {
            return SseChatEmitter.TerminalReconcileResult.UNKNOWN;
        }
        SseChatEmitter out = this.registry.find(runId);
        if (out == null) {
            out = this.registry.of(runId);
        }
        return out == null ? SseChatEmitter.TerminalReconcileResult.UNKNOWN
                : out.reconcileTerminalFrame(reason);
    }

    /**
     * 以记录身份执行统一终帧对账（供扫描/通知等无当前身份的入口调用）。
     */
    public SseChatEmitter.TerminalReconcileResult reconcileTerminalFrame(String runId, long tenantId, long userId,
                                                                         String reason) {
        RunSnapshot snapshot;
        try {
            snapshot = this.store.get(runId, tenantId, userId);
        } catch (RuntimeException ex) {
            log.warn("terminal frame reconcile snapshot read failed runId={} (fail closed)", runId, ex);
            return SseChatEmitter.TerminalReconcileResult.UNKNOWN;
        }
        if (!RunStore.isSnapshotContextValid(snapshot)) {
            log.warn("terminal frame reconcile refused: snapshot context missing or invalid runId={}", runId);
            return SseChatEmitter.TerminalReconcileResult.UNKNOWN;
        }
        try (RunContextScope.Scope ignored = RunContextScope.open(
                new TenantUser(snapshot.getTenantId(), snapshot.getUserId()), snapshot.getLanguage())) {
            return reconcileTerminalFrameInScope(runId, reason);
        }
    }

    private SseChatEmitter.TerminalReconcileResult reconcileTerminalFrameBestEffort(String runId, String reason) {
        try {
            return reconcileTerminalFrameInScope(runId, reason);
        } catch (RuntimeException ex) {
            log.warn("terminal frame reconcile failed runId={} reason={} (bounded retry later)", runId, reason, ex);
            return SseChatEmitter.TerminalReconcileResult.UNKNOWN;
        }
    }

    /**
     * 单条轮次投影；存在性由外层 {@link Optional} 承载（快照缺失 = empty）。
     */
    private record RunListItem(Map<String, Object> fields) {

        private RunListItem {
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(
                    Objects.requireNonNull(fields, "fields must not be null")));
        }
    }

    /**
     * <b>恢复扫描的轻量投影</b>：只保留"该不该接管"的判据字段。
     *
     * <h2>省掉的是什么、为什么能省</h2>
     * API 列表面（{@link #listRun}）要展示明细，因此带 {@code ledgerCounts}（只读
     * {@code ai:idem} 里的小型元数据投影，不再 {@code LRANGE 0 -1} 整份台账）、{@code messageCount}、
     * 心跳时刻与逐条 {@code pending} 载荷；
     * 恢复扫描只问"取消 / 终态 / 未决外部输入 / 僵尸 / 活动锚点"，这些字段一个也不读：
     * <ul>
     * <li>{@code ledgerCounts}：每轮一次 {@code LLEN} + 一次 {@code HGETALL}。{@code HGETALL} 的复杂度是
     *     O(索引 HASH 的字段数)，字段数与台账长度<b>同阶</b>（每条工具执行一个索引字段 + 一条投影字段），
     *     因此读侧代价仍随台账长度线性增长；省掉的是 {@code resultText} 正文的网络传输与整份大 JSON 的
     *     重复解析。候选越多越慢的"正文全表读"已从列表面移走（审计 S4）；</li>
     * <li>{@code lastBeatAtMs}：多一次键读，且只服务 {@code SUSPENDED} 的展示年龄 ——
     *     僵尸判据用的是<b>业务</b>活动锚点，心跳本来就不参与（R1-09），恢复侧不读它；</li>
     * <li>{@code messageCount}/{@code pending}：只看条数与详情，恢复判据只用 {@code pendingUnresolved}/
     *     {@code unresolvedExternal}（同一份 {@code pendings} 派生，不多读一次）。</li>
     * </ul>
     *
     * <p><b>安全判据一个不少</b>：{@code cancelled}（Redis 为准的取消旗标）、{@code status}（终态）、
     * {@code pendingUnresolved}/{@code unresolvedExternal}（未决外部项）、
     * {@code activeAtMs}（业务活动锚点）与 {@code zombieRunning}（超龄 RUNNING）都在。
     */
    private ImportAcceptanceRecovery importAcceptanceRecovery;

    @Autowired(required = false)
    public void setImportAcceptanceRecovery(ImportAcceptanceRecovery recovery) {
        this.importAcceptanceRecovery = recovery;
    }

    private void recoverImportCommitting(String runId, long tenantId, long userId) {
        if (this.importAcceptanceRecovery == null) {
            return;
        }
        try {
            this.importAcceptanceRecovery.recoverRun(runId, tenantId, userId);
        } catch (RuntimeException ex) {
            log.warn("import acceptance recovery failed runId={} (will retry next scan)", runId, ex);
        }
    }

    private Optional<RunListItem> recoveryRun(String runId, long tenantId, long userId, long expectedDueAtMs,
                                              String recoveryMember, RunSnapshot snapshot) {
        recoverImportCommitting(runId, tenantId, userId);
        List<PendingToolCall> pendings;
        boolean pendingUnknown = false;
        try {
            pendings = this.store.pendings(runId);
        } catch (RuntimeException ex) {
            pendingUnknown = true;
            pendings = List.of();
            log.warn("recovery discovery pending read failed runId={} (treating pending state as UNKNOWN; no defer, no execute)",
                    runId, ex);
        }
        CancellationRegistry.CancelState cancelState = this.cancellations.cancelState(runId);
        if (cancelState == CancellationRegistry.CancelState.UNKNOWN) {
            // 与列表面同一口径：UNKNOWN 按"未取消"继续，但绝不当成"已确认未取消"写回任何状态。
            if (log.isDebugEnabled()) {
                log.debug("discovery: cancel state unknown, continuing scan as not cancelled runId={}", runId);
            }
        }
        long activeAtMs = activeAtMs(snapshot);
        reconcileRecoveryDue(runId, tenantId, userId, expectedDueAtMs, snapshot, pendings, pendingUnknown);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("runId", runId);
        item.put("tenantId", snapshot.getTenantId());
        item.put("userId", snapshot.getUserId());
        item.put("status", snapshot.getStatus());
        item.put("updatedAtMs", snapshot.getUpdatedAtMs());
        item.put("dueAtMs", expectedDueAtMs);
        item.put("recoveryMember", recoveryMember);
        item.put("activeAtMs", activeAtMs);
        item.put("cancelled", cancelState == CancellationRegistry.CancelState.CANCELLED);
        item.put("zombieRunning", isZombieRunning(snapshot, activeAtMs));
        item.put("pendingUnknown", pendingUnknown);
        item.put("hasExternalItem", !pendingUnknown && ResumeRecoveryPolicy.hasNonBackendExternalItem(pendings));
        item.put("pendingUnresolved", pendingIds(pendings, false));
        item.put("unresolvedExternal", pendingIds(pendings, true));
        return Optional.of(new RunListItem(item));
    }

    private static final long TERMINAL_RECOVERY_RETRY_DELAY_MS = 3_000L;

    private void reconcileRecoveryDue(String runId, long tenantId, long userId, long expectedDueAtMs,
                                      RunSnapshot snapshot, List<PendingToolCall> pendings, boolean pendingUnknown) {
        if (RunSnapshot.isTerminal(snapshot.getStatus())) {
            reconcileTerminalRecoveryCandidate(runId, tenantId, userId, expectedDueAtMs);
        } else {
            boolean noDefer = !pendingUnknown
                    && RunSnapshot.SUSPENDED.equals(snapshot.getStatus())
                    && ResumeRecoveryPolicy.hasNonBackendExternalItem(pendings);
            if (!noDefer && !pendingUnknown) {
                this.store.isRecoveryCandidateDeferred(runId, tenantId, userId, expectedDueAtMs,
                        System.currentTimeMillis() + this.properties.getResume().getZombieAge().toMillis());
                if (isSuspendedExternalAfterDefer(runId)) {
                    this.store.advanceSuspendedRecoveryDueBestEffort(runId, tenantId, userId);
                }
            }
            this.store.ensureIdentityRecoveryDueBestEffort(runId, tenantId, userId, expectedDueAtMs);
        }
    }

    private void reconcileTerminalRecoveryCandidate(String runId, long tenantId, long userId, long expectedDueAtMs) {
        SseChatEmitter.TerminalReconcileResult result = reconcileTerminalFrameBestEffort(runId, "recovery-due");
        if (result == SseChatEmitter.TerminalReconcileResult.TERMINAL_ARCHIVED
                || result == SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED) {
            this.store.isRecoveryCandidateRemoved(runId, tenantId, userId, expectedDueAtMs);
            return;
        }
        long retryDelay = Math.min(this.properties.getResume().getZombieAge().toMillis(),
                TERMINAL_RECOVERY_RETRY_DELAY_MS);
        this.store.isRecoveryCandidateDeferred(runId, tenantId, userId, expectedDueAtMs,
                System.currentTimeMillis() + retryDelay);
    }

    /**
     * defer 之后的并发兜底复核：快照刚被并发写成 SUSPENDED 且带非 BACKEND 外部项时，不允许 defer 生效。
     */
    private boolean isSuspendedExternalAfterDefer(String runId) {
        try {
            if (!RunSnapshot.SUSPENDED.equals(this.store.runStatus(runId))) {
                return false;
            }
        } catch (RuntimeException ex) {
            log.warn("recovery post-defer status recheck failed runId={} (defer remains, later snapshot write self-heals)",
                    runId, ex);
            return false;
        }
        try {
            return ResumeRecoveryPolicy.hasNonBackendExternalItem(this.store.pendings(runId));
        } catch (RuntimeException ex) {
            log.warn("recovery post-defer pending recheck failed runId={} (advancing due, not deferring)", runId, ex);
            return true;
        }
    }

    /**
     * 未决条目 id（{@code externalOnly=true} ⇒ 只留外部项：确认门/前端工具）。
     * 两条投影共用，避免"列表面与恢复面各写一套过滤"慢慢走偏。
     */
    private static List<String> pendingIds(List<PendingToolCall> pendings, boolean externalOnly) {
        return pendings.stream()
                .filter(pending -> PendingToolCall.PENDING.equals(pending.getStatus()))
                .filter(pending -> !externalOnly || !PendingToolCall.KIND_BACKEND.equals(pending.getKind()))
                .map(PendingToolCall::getToolCallId)
                .toList();
    }

    /**
     * RUNNING 且业务活动已超龄 ⇒ 僵尸轮（两条投影同一判据、同一窗口）。
     */
    private boolean isZombieRunning(RunSnapshot snapshot, long activeAtMs) {
        return RunSnapshot.RUNNING.equals(snapshot.getStatus())
                && System.currentTimeMillis() - activeAtMs > this.properties.getResume().getZombieAge().toMillis();
    }

    /**
     * 该轮的"活跃时刻"：取<b>较新者</b> ——
     * 快照 {@code updatedAtMs}（工具落定/挂起/终态写入的时刻）与
     * {@link RunStore#lastActivityAtMs(String)}（最后一条<b>非心跳</b>业务帧的时刻）。
     *
     * <p>
     * 为什么必须双条件：快照只在"轮次结构变化"时刷新，<b>长流式轮次</b>（一次模型调用吐几十秒正文、
     * 中途不落定任何工具）会让 {@code updatedAtMs} 长时间不动 —— 只看它就会把正在流式产出的活轮
     * 判成僵尸并强行接管（第二次执行同一轮）。业务帧时间戳覆盖了流式与工具帧，两者取较新即
     * "只要有业务前进就不算僵尸"。
     *
     * <p>
     * <b>为什么不用 {@link RunStore#lastEventAtMs(String)}</b>：那个口径包含心跳（"进程还活着"），
     * 而僵尸判据问的是"<b>业务</b>是否还在前进"。心跳一拍就刷新会让卡死的轮永远年轻（R1-09 的
     * "心跳掩盖卡死"）。挂起等人的轮状态是 {@code SUSPENDED}，本来就不在本判据的 RUNNING 分支里。
     */
    public long activeAtMs(RunSnapshot snapshot) {
        long lastEvent = this.store.lastActivityAtMs(snapshot.getRunId());
        return Math.max(snapshot.getUpdatedAtMs(), lastEvent);
    }

    /**
     * 只读判据：本进程是否仍有该轮执行体（续跑中或首轮驱动中），供续租存活复核。
     */
    public boolean isResuming(String runId) {
        if (StringUtils.isBlank(runId)) {
            return false;
        }
        try {
            if (this.chatService != null && this.chatService.isDriving(runId)) {
                return true;
            }
            return this.resuming.containsKey(LocalRunKey.of(runId));
        } catch (RuntimeException ex) {
            log.warn("isResuming probe failed runId={} (treating as not resuming)", runId, ex);
            return false;
        }
    }

    /**
     * 单轮明细（台账 + 待决条目 + 历史角色序列）。
     */
    public Map<String, Object> describe(String runId) {
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot == null) {
            return Map.of("exists", false);
        }
        List<Message> history = this.codec.deserializeAll(snapshot.getMessageJson());
        List<String> roles = history.stream()
                .map(message -> message.getMessageType().name())
                .collect(Collectors.toList());
        List<PendingToolCall> pendings = this.store.pendingsLenient(runId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("exists", true);
        out.put("snapshot", snapshot.asMap());
        out.put("context", snapshot.getContext());
        out.put("historyRoles", roles);
        out.put("inFlight", snapshot.getInFlightToolCalls().stream().map(PendingToolCall::asMap).toList());
        out.put("pending", pendings.stream().map(PendingToolCall::asMap).toList());
        out.put("ledgerCounts", this.store.ledgerCounts(runId));
        out.put("instanceId", this.store.instanceId());
        // 批次2（AR-01 / AR-09）：**失败现场**只读判据。
        // 全部来自 Redis（快照 + 台账 + 待决条目），不新增 DB 读写。
        out.put("failureScene", failureScene(snapshot, pendings, history));
        out.put("keys", describeKeys(runId, snapshot));
        return out;
    }

    /**
     * 失败现场（只读、只来自 Redis）：{@code code/message/partialChars/toolCallsSettled/ledgerCount}。
     *
     * <p><b>边界（AR-01）</b>：失败现场<b>不</b>依赖 DB 新增列/写入 —— 快照的 {@code error} 与帧归档
     * 就是现场本身；超过 24h（Redis 运行态到期）后不可恢复，这是如实登记的限制。
     */
    private Map<String, Object> failureScene(RunSnapshot snapshot, List<PendingToolCall> pendings,
                                             List<Message> history) {
        Map<String, Object> scene = new LinkedHashMap<>();
        scene.put("status", snapshot.getStatus());
        scene.put("error", snapshot.getError());
        scene.put("finalText", snapshot.getFinalText());
        scene.put("partialChars", StringUtils.length(snapshot.getAssistantContent()));
        scene.put("toolCallsSettled", pendings.stream()
                .noneMatch(pending -> PendingToolCall.PENDING.equals(pending.getStatus())
                        && !PendingToolCall.KIND_BACKEND.equals(pending.getKind())));
        scene.put("toolPairsComplete", hasCompleteToolPairs(history));
        scene.put("attempts", snapshot.getAttempts());
        return scene;
    }

    /**
     * 运维面键表（同一个入口拼键，不另拼字符串）。
     *
     * <p>包含 {@code lockTask} / {@code lockJob}：资源互斥锁（{@link LeaseKeys}）按 taskId 记，
     * 与 runId 记的 {@code lease}/{@code fence} <b>不是同一族键</b>。上下文里没有 taskId（页面轮）时
     * 两个值都是 null（键仍在，便于前端/运维面按固定键面取值）；有 taskId 但无 step/taskType 时
     * 只有 {@code lockJob} 为 null。
     */
    private Map<String, Object> describeKeys(String runId, RunSnapshot snapshot) {
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put("state", this.store.runKey(runId));
        keys.put("pending", this.store.pendingKey(runId));
        keys.put("ledger", this.store.ledgerKey(runId));
        keys.put("xevents", this.store.xeventsKey(runId));
        keys.put("claim", this.store.claimKey(runId));
        // fencing 的两个契约键也要能在运维面上直接对上
        keys.put("lease", this.store.runLeaseKey(runId));
        keys.put("fence", this.store.fenceKey(runId));
        // L1 资源互斥的两把锁（按 taskId 记，随 TTL 自清，轮次回收不清）
        Long taskId = contextTaskId(snapshot);
        String jobType = contextJobType(snapshot);
        keys.put("lockTask", taskId == null || taskId <= 0L ? null : LeaseKeys.task(taskId));
        keys.put("lockJob", taskId == null || taskId <= 0L || jobType == null ? null : LeaseKeys.job(taskId, jobType));
        return keys;
    }

    /**
     * 快照上下文里的 taskId（null = 页面轮/无 taskId）。
     */
    private static Long contextTaskId(RunSnapshot snapshot) {
        Object value = snapshot.getContext().get("taskId");
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? null : Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException ex) {
            log.warn("Ignoring non-numeric context taskId runId={}", snapshot.getRunId(), ex);
            return null;
        }
    }

    /**
     * 快照上下文里的作业类型（JOBTYPE 的<b>来源</b>）：取 {@code step}，缺省取 {@code taskType}。
     *
     * <p>两者在既有上下文里同义（{@code AiContext.of(page, taskType, step, taskId, extra)}：
     * 导出页 {@code taskType=EXPORT, step=EXPORT}）；大写归一交给 {@link LeaseKeys#normalizeJobType}。
     */
    private static String contextJobType(RunSnapshot snapshot) {
        for (String field : List.of("step", "taskType")) {
            Object value = snapshot.getContext().get(field);
            if (StringUtils.isNotBlank(ObjectUtils.toString(value, (String) null))) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    public ResumeResult resume(String runId) {
        // 调用线程已用 AiTrace#markResumeReason 标注过的，尊重它；未标注（运维端点 / 单测直调）按 manual 记。
        String marked = AiTrace.currentResumeReason();
        return resumeWithReason(runId, false, StringUtils.defaultIfBlank(marked, RESUME_MANUAL));
    }

    /**
     * 续跑（带<b>续跑原因</b>）：原因只影响日志面（{@code turn_start.resumeReason}），不改变续跑判据。
     *
     * <p>为什么不重载 {@code resume(...)}：第三个参数写成 {@code String} 会让既有的
     * {@code resume(runId, false, null)} 变成"String 与 Lease 都匹配"的歧义调用（编译红）。
     * 四个取值见 {@link #RESUME_STARTUP} / {@link #RESUME_MANUAL} / {@link #RESUME_DEADCARD} /
     * {@link #RESUME_REATTACH}。
     */
    public ResumeResult resumeWithReason(String runId, String resumeReason) {
        return resumeWithReason(runId, false, resumeReason);
    }

    /**
     * 续跑（幂等 + 互斥 + 取消优先 + 可选僵尸接管）—— <b>自抢重载</b>：由本类取得续跑权租约。
     *
     * <p>既有调用方（{@code StartupResumeRunner} 的启动/僵尸扫描、{@code AiController} 的运维端点）
     * <b>零改动</b>即获得 fencing：
     * <ol>
     * <li>抢 {@code ai:lease:run:<runId>}；抢不到（且本仓有租约设施）⇒ {@code LEASE_HELD_ELSEWHERE}，
     * 什么都不动；无租约设施（单测/降级装配）⇒ 走原路径，由进程内互斥兜底；</li>
     * <li>走带租约重载 {@link #resume(String, boolean, LeaseService.Lease)}；</li>
     * <li>非 {@code ACCEPTED} 且结局在<b>归还白名单</b>内（{@link Outcome#isLeaseReleasable()}，
     * {@code IN_PROGRESS} 与 {@code LEASE_HELD_ELSEWHERE} 不在其中 = 有人正在用这一任）
     * ⇒ 当场还租；{@code ACCEPTED} ⇒ 交续租调度器（终态由 {@code RunStore.save} 释放）。
     * <b>三个条件都必要</b>：
     * <ul>
     * <li><b>只还自己创建的</b>（{@code AcquireResult#created()}）—— 可重入命中的租约属于等待方
     * 或另一个并发调用方；</li>
     * <li><b>只在无人接管的结局下还</b>—— 创建者也可能输掉 {@code resuming} 互斥
     * （{@code IN_PROGRESS}），此时它手里的租约正被胜方使用，"创建者"身份并不等于"可以删"。</li>
     * <li><b>重挂给旧驱动时不还</b>（{@code LEASE_REARMED}）—— 这一任已被本进程仍在跑的旧驱动接手，
     * 还租等于把它围栏在外且无人驱动；后续续租登记失败的异常分支同样按此判定，不按"创建者"归还。</li>
     * </ul>
     * 合起来才是完整口径：<b>租约跟"这一轮还有没有人管"走，不跟"是谁建的"走</b>。</li>
     * </ol>
     *
     * @param forceTakeover 仅由<b>启动自动续跑</b>使用的僵尸接管开关：为 true 时允许
     *                      接管"状态仍是 {@code RUNNING} 但已超龄"的轮次（上一进程死在模型调用中间留下的僵尸轮）。
     *                      运维端点不传这个开关（{@code false}），保持"RUNNING 一律 409"的保守语义。
     */
    public ResumeResult resume(String runId, boolean forceTakeover) {
        // 调用方只有启动扫描：僵尸接管 = 死卡（deadcard），常规启动扫描 = startup
        return resumeWithReason(runId, forceTakeover, forceTakeover ? RESUME_DEADCARD : RESUME_STARTUP);
    }

    /**
     * 续跑（原因 + 僵尸接管开关）：自抢续跑权租约，其余与 {@link #resume(String, boolean, LeaseService.Lease)} 同构。
     */
    public ResumeResult resumeWithReason(String runId, boolean forceTakeover, String resumeReason) {
        // ===== 身份作用域：抢租 / 还租 / 续租判据都必须落在<b>记录身份</b>下 =====
        // 租约键（{@code ai:lease:run:{<t>:<u>}:run:<id>}）由身份拼出：抢租发生在读快照之前，
        // 若用调用线程身份（定时线程 = 无身份）拼键会直接失败 —— 真实那一轮既没被围栏，
        // 又会被另一实例当成"无人持有"再次接管（双驱动）。因此身份必须在<b>进入本方法时</b>就定下来：
        // 调用方（启动扫描 = 索引成员身份 / 确认门 = 交棒时的记录身份 / HTTP = 请求身份）负责给出。
        TenantUser identity = RequestContextUtils.currentOrNull();
        // 进程内互斥的本地键（身份 + runId）：同 runId 不同身份是两轮，不得互相判成 IN_PROGRESS。
        // 键在<b>入口</b>定一次并一路沿用 —— 中途的 RunContextScope 会按记录身份覆盖线程身份，
        // 若在 finally 里现取，摘除键会与登记键不同（互斥位永久占住）。
        String resumeKey = LocalRunKey.of(identity, runId);
        try (RunContextScope.Scope ignored = RunContextScope.open(identity)) {
            ResumeResult versionDenied = conversationVersionPreflight(runId);
            if (versionDenied != null) {
                return versionDenied;
            }
            // ===== 接管前初检 =====
            // 抢租会把 fence 推到新 epoch（旧驱动从此只读），所以"驱动还活着"的判定必须在<b>还没夺权</b>时做。
            // 否则"先抢租 → 复核发现驱动还活 → 拒绝并把租约还掉"的净结果是
            // 「fence 已推进 + 租约被删 + 无人驱动」：原驱动被围栏在外，这一轮再也没人推。
            if (forceTakeover) {
                ResumeResult refused = takeoverPreCheck(runId);
                if (refused != null) {
                    return refused;
                }
            }
            LeaseService leases = this.store.leaseService();
            boolean fresh = false;
            LeaseService.Lease lease = null;
            if (leases != null) {
                LeaseService.AcquireResult acquired = this.store.acquireRunLease(runId);
                if (acquired.outcome() == LeaseService.AcquireOutcome.HELD_ELSEWHERE) {
                    return new ResumeResult(Outcome.LEASE_HELD_ELSEWHERE, Map.of("runId", runId, "resumed", false,
                            "reason", "LEASE_HELD_ELSEWHERE", "instanceId", this.store.instanceId()));
                }
                if (acquired.outcome() == LeaseService.AcquireOutcome.ACQUIRED && acquired.lease() == null) {
                    return new ResumeResult(Outcome.STATE_UNKNOWN, Map.of("runId", runId, "resumed", false,
                            "reason", "LEASE_UNAVAILABLE", "code", ErrorCodes.AI_REDIS_UNAVAILABLE));
                }
                // UNAVAILABLE 与 leaseService == null 必须分开：显式无租约设施才走无围栏路径；已配置设施不可确认时
                // 后续 authorityResumeResult 在工具重建/驱动前返回 STATE_UNKNOWN/LEASE_UNAVAILABLE。
                // 所有权口径：<b>谁创建谁释放</b>。只有真正建出这一任的调用方才允许交调度器/还租；
                // 命中现值（同主重入）时 created=false —— 用"抢占前 epoch"推断是错的：并发同主双抢时
                // 两边读到同一个前置状态，于是败方（撞 resuming 互斥 → IN_PROGRESS）会去还胜方的租约，
                // 把胜方的 fencing 写打回 plain SET（harness lease-scripts 实锤）。
                lease = acquired.lease();
                fresh = acquired.created();
            }
            ResumeResult result;
            try {
                result = resumeInternal(runId, resumeKey, forceTakeover, lease, fresh, resumeReason);
            } catch (RuntimeException ex) {
                if (fresh && leases != null) {
                    leases.isReleased(lease);
                }
                throw ex;
            }
            if (fresh) {
                handleFreshLease(runId, leases, lease, fresh, result, resumeKey, identity);
            }
            return result;
        }
    }

    private void handleFreshLease(String runId, LeaseService leases, LeaseService.Lease lease, boolean fresh,
                                  ResumeResult result, String resumeKey, TenantUser identity) {
        // 本任租约是否已"重挂给仍在跑的旧驱动"（LEASE_REARMED）：重挂后租约由旧驱动继续持有，
        // 它<b>不是</b>"本次创建失败、可归还"的那一任 —— 归还 = 把旧驱动围栏在外 + 这一轮无人驱动。
        boolean rearmed = false;
        try {
            if (result.outcome() == Outcome.ACCEPTED) {
                // 续租带上存活判据 —— 本进程仍在续跑（resuming 表里有它）且快照非终态；
                // 驱动任务收尾（finally 里摘除 resuming）后下一拍即停续租并还租，
                // 于是"驱动线程异常退出、快照停在 RUNNING"不会留下永远续租的僵尸租约。
                // 判据在续租线程上执行：身份随租约携带（不是"那一拍线程碰巧是谁"）；
                // 互斥键也用<b>本拍登记的那一把</b>（续租线程没有身份，现取会拼键失败）。
                leases.markDriving(lease,
                        () -> this.resuming.containsKey(resumeKey) && isSnapshotNotTerminal(runId, identity),
                        identity);
            } else if (result.body() != null
                    && result.body().get(LEASE_REARMED_KEY) instanceof Boolean rearmedFlag
                    && BooleanUtils.isTrue(rearmedFlag)) {
                // ===== 同实例收口：租约重挂给仍在跑的旧驱动，<b>不得还租</b> =====
                // 还租会让旧驱动被 fence 围栏在外、且这一轮无人驱动；新起驱动又会共享同一份进程内租约视图
                // （旧驱动的写照样放行）⇒ 双驱动。故把这一任交给旧驱动续租：
                // 先摘掉可能仍是旧 epoch 的续租任务（它会在下一拍判 LOST 自行停，留着会让新任务登记不上），
                // 再按"本进程仍有该轮驱动登记 && 快照非终态"起续租 —— 驱动收尾后下一拍即停续租并还租。
                // 置位必须早于下面两步：stopDriving 之后的任何异常都不再走"按所有权归还"（见 catch）。
                rearmed = true;
                leases.stopDriving(lease);
                leases.markDriving(lease, () -> this.chatService != null && this.chatService.isDriving(runId)
                        && isSnapshotNotTerminal(runId, identity), identity);
                log.info("resume authority reattached to live driver in this process runId={} epoch={} (no new driver, lease not released)", runId,
                        lease.epoch());
            } else if (result.outcome().isLeaseReleasable()) {
                // 只有"确认无人会接手"的结局才还租。IN_PROGRESS = 本进程已有胜方在跑 ——
                // 创建者输掉 resuming 互斥时，它手里这份租约仍是胜者落库前用的那一任，
                // 还了就把胜方的 fencing 写打回 plain SET（fence 键不再推进）。
                // 按本调用创建的那一任精确释放，不能删 current held 上可能已换代的新租约。
                leases.isReleased(lease);
            }
        } catch (RuntimeException ex) {
            if (!rearmed) {
                // 本次创建（fresh=true）且未重挂的租约没交成续租任务：按<b>本调用这一任</b>精确归还后再抛
                // （token 条件删除，不碰 current held 上可能已换代的新租约）。留着等 TTL
                // 会多出一段"无人续租、也没人知道它已无主"的窗口。
                leases.isReleased(lease);
                log.warn("resume renew registration failed, returning created lease runId={} epoch={}", runId,
                        lease == null ? -1L : lease.epoch(), ex);
            } else {
                // LEASE_REARMED：这一任已经属于仍在跑的旧驱动，归还会把旧驱动围栏在外且无人驱动。
                // 续租任务没登记上时宁可让租约按 TTL 自然到期（旧驱动的写随即被 fence 拦住），也不删它。
                log.warn("resume reattach renew registration failed, keeping lease runId={} epoch={} (old driver still on this run; releasing would leave the fence out with no driver; waiting TTL or old driver cleanup)", runId,
                        lease == null ? -1L : lease.epoch(), ex);
            }
            throw ex;
        }
    }

    /**
     * <b>接管前初检</b>：zombie 接管（{@code forceTakeover=true}）在<b>抢租之前</b>先判一次
     * "驱动是否还活着"，活着就<b>什么都不动</b>地拒绝（不抢租 ⇒ fence 不推进、不还租）。
     *
     * <p>两条证据（与抢租后的复核同源，只是提前）：
     * <ol>
     * <li><b>本进程的驱动方仍持有效租约</b>（{@code isDriving} && 进程内 epoch &gt; 0）——
     *     登记本身只说明"线程还在"，租约还在才说明"它仍是这一轮的主人"；</li>
     * <li><b>业务活动锚点仍在僵尸窗口内</b>（快照 RUNNING 且 {@code activeAtMs} 距今 ≤
     *     {@code app.ai.resume.zombie-age}）—— 判活方那一拍之后业务又前进了。</li>
     * </ol>
     *
     * <p>返回 {@code null} = 通过初检（继续抢租，按 fresh 决定后续）；不通过 = {@code ALREADY_RUNNING}。
     */
    private ResumeResult takeoverPreCheck(String runId) {
        if (this.chatService != null && this.chatService.isDriving(runId)
                && (this.store.leaseService() == null || this.store.heldRunEpoch(runId) > 0L)) {
            return refuseTakeover(runId, "DRIVER_ALIVE_IN_PROCESS", null, null);
        }
        // 租约此刻已被某方持有（别人 / 或本进程别的驱动方）：不再做活动初检，把结论交给抢租与抢租后的复核 ——
        // 别人持有 ⇒ LEASE_HELD_ELSEWHERE（比"活动还新"更具体、也是既有对外语义）；
        // 本进程重入（created=false）⇒ 抢租后按 !fresh 拒绝（不动租约）。
        LeaseService facility = this.store.leaseService();
        if (facility != null) {
            boolean leaseHeld;
            try {
                leaseHeld = facility.isHeld(this.store.runLeaseKey(runId));
            } catch (RuntimeException ex) {
                // 探针读不出来 ≠ 没人持有：按"有人持有"处理，把结论交给抢租脚本（它会给出权威答案）
                log.warn("pre-takeover lease read failed runId={} (left to acquire decision)", runId, ex);
                leaseHeld = true;
            }
            if (leaseHeld) {
                return null;
            }
        }
        RunSnapshot snapshot;
        try {
            snapshot = this.store.get(runId);
        } catch (RuntimeException ex) {
            // 读不出来不是"可以接管"：交给常规入口的 STATE_UNKNOWN 等既有分支处理（这里不改变方向）
            log.warn("pre-takeover snapshot read failed runId={} (falling back to normal entry)", runId, ex);
            return null;
        }
        if (snapshot == null || !RunSnapshot.RUNNING.equals(snapshot.getStatus())) {
            return null;
        }
        long activeAtMs = activeAtMs(snapshot);
        long zombieAgeMs = this.properties.getResume().getZombieAge().toMillis();
        long activeAgeMs = System.currentTimeMillis() - activeAtMs;
        if (activeAgeMs <= zombieAgeMs) {
            return refuseTakeover(runId, "ACTIVITY_ADVANCED", activeAtMs, activeAgeMs);
        }
        return null;
    }

    /**
     * 接管否决的统一出口（初检与抢租后复核共用；形态 = {@code ALREADY_RUNNING} + 具名 reason）。
     */
    private ResumeResult refuseTakeover(String runId, String reason, Long activeAtMs, Long activeAgeMs) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("resumed", false);
        body.put("reason", reason);
        if ("DRIVER_ALIVE_IN_PROCESS".equals(reason)) {
            body.put("driverAlive", true);
            log.warn("zombie takeover denied runId={}: driver in this process still holds the lease (no steal, no release, driver unaffected)",
                    runId);
        } else {
            body.put("activeAtMs", activeAtMs);
            body.put("activeAgeMs", activeAgeMs);
            log.warn("zombie takeover denied runId={}: business activity within zombie window ({}ms <= threshold {}ms) - no steal, leave to original driver",
                    runId, activeAgeMs, this.properties.getResume().getZombieAge().toMillis());
        }
        body.put("instanceId", this.store.instanceId());
        return new ResumeResult(Outcome.ALREADY_RUNNING, body);
    }

    /**
     * 续跑（<b>带租约重载</b>）：调用方已经是续跑权的主人，本方法<b>不再自抢</b>，
     * 只校验归属 —— {@code LeaseService#verifyHeld(key, epoch)}（<b>对着 Redis 真值</b>，一次往返）。
     *
     * <p>为什么不用"抢"来校验：确认门在等待期就持租（交棒后继续持有），自抢会走可重入短路
     * （同一个 epoch、恒成功），于是"拿着过期 epoch 的陈旧驱动方"也能进来 —— 那正是 fencing 要拦的。
     * 为什么也不只比对 {@code heldRunEpoch}（进程内视图）：TTL 到期被别人接管后，视图要等下一次
     * 续租失败才会清，这个窗口里视图会说谎，而本方法正是"要不要驱动这一轮"的入口。
     * 对真值校验才能让"租约已被别的实例接管"在入口处变成 {@link Outcome#LEASE_HELD_ELSEWHERE}；
     * 设施不可用则继续到 authorityResumeResult，在任何工具重建/驱动前失败关闭。
     *
     * <p>租约的收尾职责在<b>调用方</b>：本方法不 {@code markDriving}、不 {@code release}
     * （确认门在 {@code runResume} 里做；自抢重载在自己那一层做）。
     *
     * @param lease 调用方持有的租约；{@code null} = 无租约降级（单测/无 Redis 装配），
     *              此时只由进程内互斥排他 —— 与单实例语义一致
     */
    public ResumeResult resume(String runId, boolean forceTakeover, LeaseService.Lease lease) {
        // 决策回灌/挂起重挂等入口：未显式标注原因时按 reattach 记（"其余续跑入口"的兜底口径）。
        // fresh=false：租约由调用方持有（本方法不抢也不还），抢租后的复核因此可以安全否决
        // （拒绝不动租约 ⇒ 不会出现"fence 已推进 + 无人驱动"，见 {@link #takeoverPreCheck}）。
        return resumeInternal(runId, LocalRunKey.of(runId), forceTakeover, lease, false, RESUME_REATTACH);
    }

    /**
     * 续跑的<b>状态写被拒</b>后的 typed 结局：区分"取消已先到"与"续跑权已丢/不可确认"。
     *
     * <p>为什么必须再读一次：{@link RunStore#isStatusSavedUnlessCancelled} 的 {@code false} 同时覆盖取消守卫
     * 与只读写门（丢租 / 设施不可用 / fence 已被接管）。取消 ⇒ {@code cancelStateOutcome} 的既有取消
     * 收尾（{@code ALREADY_CANCELLED} / {@code CANCEL_STATE_UNKNOWN}）；否则按状态未知收口，
     * <b>两者都不驱动</b>。
     */
    private ResumeResult resumeStatusWriteRefused(String runId, Map<String, Object> body) {
        ResumeResult cancelled = cancelStateOutcome(runId, body);
        if (cancelled != null) {
            return cancelled;
        }
        body.put("resumed", false);
        body.put("reason", "STATE_UNKNOWN");
        body.put("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        return new ResumeResult(Outcome.STATE_UNKNOWN, body);
    }

    /**
     * 历史里的 {@code tool_calls} 与 {@code tool} 响应 id 集合必须相等（配对完整）。
     */
    static boolean hasCompleteToolPairs(List<Message> history) {
        Set<String> calls = new LinkedHashSet<>();
        Set<String> responses = new LinkedHashSet<>();
        for (Message message : ObjectUtils.getIfNull(history, List.<Message>of())) {
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                calls.addAll(toolCallIds(assistant));
            }
            if (message instanceof ToolResponseMessage toolResponse && toolResponse.getResponses() != null) {
                responses.addAll(toolResponseIds(toolResponse));
            }
        }
        return calls.equals(responses);
    }

    private static Set<String> toolCallIds(AssistantMessage assistant) {
        Set<String> calls = new LinkedHashSet<>();
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            if (call.id() != null) {
                calls.add(call.id());
            }
        }
        return calls;
    }

    private static Set<String> toolResponseIds(ToolResponseMessage toolResponse) {
        Set<String> responses = new LinkedHashSet<>();
        for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
            if (response.id() != null) {
                responses.add(response.id());
            }
        }
        return responses;
    }

    /**
     * 续跑失败的用户面短句：按当前运行上下文语言取 {@code messages_en}；未注入
     * MessageSource 时走 en 常量，绝不回落到异常原文。
     */
    String resumeFailedMessage() {
        String language = RequestContextUtils.currentLocale();
        if (!ReplyLanguage.of(language).isEnglish()) {
            return AI_RESUME_FAILED_MESSAGE;
        }
        if (this.messageSource != null) {
            try {
                return this.messageSource.getMessage("error." + ErrorCodes.AI_RESUME_FAILED, null,
                        RequestContext.EN.equals(language) ? Locale.ENGLISH : Locale.SIMPLIFIED_CHINESE);
            } catch (NoSuchMessageException ex) {
                log.warn("messages_en missing error.{}, falling back to en whitelist", ErrorCodes.AI_RESUME_FAILED, ex);
            }
        }
        return AI_RESUME_FAILED_MESSAGE_EN;
    }

    private ResumeResult resumeInternal(String runId, String resumeKey, boolean forceTakeover,
                                        LeaseService.Lease lease, boolean freshLease, String resumeReason) {
        ResumeResult versionDenied = conversationVersionPreflight(runId);
        if (versionDenied != null) {
            return versionDenied;
        }
        ResumeResult leaseDenied = verifyResumeLease(runId, lease);
        if (leaseDenied != null) {
            return leaseDenied;
        }
        if (this.resuming.putIfAbsent(resumeKey, Boolean.TRUE) != null) {
            return new ResumeResult(Outcome.IN_PROGRESS, Map.of("runId", runId, "resumed", false,
                    "reason", "RESUME_IN_PROGRESS", "instanceId", this.store.instanceId()));
        }
        ResumeState state = new ResumeState(runId, resumeKey, lease, freshLease, resumeReason);
        try {
            registerFreshLeaseRenewal(state);
            ResumeResult result = loadResume(state);
            if (result != null) {
                return result;
            }
            result = checkResumeAdmission(state, forceTakeover);
            if (result != null) {
                return result;
            }
            restoreResumeHistory(state);
            result = rebuildResumeTools(state);
            if (result != null) {
                return result;
            }
            result = parkResumeIfDue(state);
            if (result != null) {
                return result;
            }
            state.fixedSuccessText = fixedLaunchSuccessText(state);
            if (state.fixedSuccessText == null) {
                result = compactResumeHistory(state);
                if (result != null) {
                    return result;
                }
            }
            return completeResumeHandoff(state);
        } finally {
            finishResume(state);
        }
    }

    /**
     * fresh 租约在准备动作前登记续租；登记失败由外层 fresh 所有权归还路径收口。
     */
    private void registerFreshLeaseRenewal(ResumeState state) {
        if (!state.freshLease || state.lease == null) {
            return;
        }
        LeaseService leases = this.store.leaseService();
        if (leases == null) {
            return;
        }
        TenantUser identity = RequestContextUtils.currentOrNull();
        leases.markDriving(state.lease,
                () -> this.resuming.containsKey(state.resumeKey) && isSnapshotNotTerminal(state.runId, identity),
                identity);
    }

    /**
     * Task 2：先只读 snapshot/session/version 再抢租；resume(Lease)/resumeInternal 复用以覆盖续租、
     * loadResume 与终态对账前的再次校验。非 CURRENT 按既有版本异常失败关闭，snapshot/session 不可知
     * 返回 typed 结局且不产生 lease/业务写。
     */
    private ResumeResult conversationVersionPreflight(String runId) {
        RunSnapshot snapshot;
        try {
            snapshot = this.store.get(runId);
        } catch (AiStateUnavailableException ex) {
            log.warn("resume version preflight snapshot read failed runId={} (fail-closed, no lease)", runId, ex);
            return new ResumeResult(Outcome.STATE_UNKNOWN, Map.of("runId", runId, "resumed", false,
                    "reason", "STATE_UNKNOWN", "code", ErrorCodes.AI_REDIS_UNAVAILABLE));
        }
        if (snapshot == null) {
            return new ResumeResult(Outcome.NOT_FOUND, Map.of("runId", runId, "resumed", false,
                    "reason", "UNKNOWN_RUN", "instanceId", this.store.instanceId()));
        }
        try {
            if (snapshot.getTenantId() == null || snapshot.getUserId() == null) {
                this.store.requireCurrentConversationVersion(snapshot.getSessionId());
            } else {
                this.store.requireCurrentConversationVersion(snapshot.getSessionId(), snapshot.getTenantId(),
                        snapshot.getUserId());
            }
        } catch (CodedIllegalArgumentException ex) {
            log.warn("resume version preflight session unresolved runId={} sessionId={} (fail-closed, no lease)",
                    runId, snapshot.getSessionId());
            return new ResumeResult(Outcome.STATE_UNKNOWN, Map.of("runId", runId, "resumed", false,
                    "reason", "SESSION_UNRESOLVED"));
        }
        return null;
    }

    /**
     * 后台再入点的会话主版本判定（只读、不抛业务异常）：仅 CURRENT 返回 true；
     * 旧版、非法、不可知、锚点缺失、快照缺失/无身份与非法会话号均返回 false，调用方必须零写入。
     */
    public boolean isConversationVersionCurrent(RunSnapshot snapshot) {
        return conversationVersionSkipCode(snapshot) == null;
    }

    /**
     * 按记录身份读取快照并判定会话主版本；读取失败/缺失一律 false。
     */
    public boolean isConversationVersionCurrent(String runId, long tenantId, long userId) {
        return "CURRENT".equals(conversationVersionStatus(runId, tenantId, userId));
    }

    /**
     * 按记录身份读取快照并返回结构化版本状态：CURRENT 或 SNAPSHOT_MISSING / VERSION_* / SESSION_* / READ_FAILED。
     */
    public String conversationVersionStatus(String runId, long tenantId, long userId) {
        if (StringUtils.isBlank(runId)) {
            return "SNAPSHOT_MISSING";
        }
        RunSnapshot snapshot;
        try {
            snapshot = this.store.get(runId, tenantId, userId);
        } catch (RuntimeException ex) {
            log.warn("background conversation version snapshot read failed runId={} (skip all writes)", runId, ex);
            return "READ_FAILED";
        }
        String skipCode = conversationVersionSkipCode(snapshot);
        return ObjectUtils.defaultIfNull(skipCode, "CURRENT");
    }

    /**
     * 返回非 CURRENT 的 discovery 跳过码；CURRENT 返回 null。必须在任何恢复副作用之前调用。
     */
    private String conversationVersionSkipCode(RunSnapshot snapshot) {
        if (snapshot == null || !RunContextScope.isUsable(snapshot.getTenantId(), snapshot.getUserId())) {
            return "SNAPSHOT_MISSING";
        }
        try {
            this.store.requireCurrentConversationVersion(snapshot.getSessionId(), snapshot.getTenantId(),
                    snapshot.getUserId());
            return null;
        } catch (AiConversationVersionException ex) {
            return ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED.equals(ex.getCode())
                    ? "VERSION_UNSUPPORTED" : "VERSION_INVALID";
        } catch (CodedIllegalArgumentException ex) {
            return "SESSION_UNRESOLVED";
        } catch (SessionPurgedException ex) {
            return "SESSION_PURGED";
        } catch (SessionExpiredException ex) {
            return "SNAPSHOT_MISSING";
        } catch (AiStateUnavailableException ex) {
            return "READ_FAILED";
        } catch (RuntimeException ex) {
            log.warn("background conversation version evaluation failed runId={} (skip all writes)",
                    snapshot.getRunId(), ex);
            return "READ_FAILED";
        }
    }

    private ResumeResult verifyResumeLease(String runId, LeaseService.Lease lease) {
        if (lease == null) {
            return null;
        }
        LeaseService leases = this.store.leaseService();
        LeaseService.Hold hold = leases == null ? LeaseService.Hold.UNAVAILABLE
                : leases.verifyHeld(lease.key(), lease.epoch(), lease.owner());
        if (hold != LeaseService.Hold.LOST) {
            return null;
        }
        return new ResumeResult(Outcome.LEASE_HELD_ELSEWHERE, Map.of("runId", runId, "resumed", false,
                "reason", "LEASE_HELD_ELSEWHERE", "staleEpoch", lease.epoch(), "heldEpoch",
                this.store.heldRunEpoch(runId), "instanceId", this.store.instanceId()));
    }

    private ResumeResult loadResume(ResumeState state) {
        state.snapshot = this.store.get(state.runId);
        if (state.snapshot == null) {
            return new ResumeResult(Outcome.NOT_FOUND, Map.of("runId", state.runId, "resumed", false,
                    "reason", "UNKNOWN_RUN", "instanceId", this.store.instanceId()));
        }
        state.sessionId = state.snapshot.getSessionId();
        if (isCrossIdentityTerminalRecovery(state.snapshot)) {
            try {
                reconcileTerminalFrame(state.runId, state.snapshot.getTenantId(), state.snapshot.getUserId(),
                        "resume-cross-identity-terminal");
            } catch (RuntimeException ex) {
                log.warn("cross-identity terminal frame reconcile failed runId={} (bounded retry later)", state.runId, ex);
            }
            state.body.put("runId", state.runId);
            state.body.put("sessionId", state.sessionId);
            state.body.put("statusBeforeResume", state.snapshot.getStatus());
            state.body.put("instanceId", this.store.instanceId());
            state.body.put("resumed", false);
            state.body.put("historyComplete", false);
            state.body.put("reason", "ALREADY_DONE");
            return new ResumeResult(Outcome.ALREADY_DONE, state.body);
        }
        state.identityScope = RunContextScope.open(
                new TenantUser(state.snapshot.getTenantId(), state.snapshot.getUserId()),
                state.snapshot.getLanguage());
        AiTrace.bind(state.runId, state.sessionId);
        AiTrace.markResumeReason(state.resumeReason);
        if (state.snapshot != null && state.snapshot.getTenantId() != null && state.snapshot.getUserId() != null) {
            recoverImportCommitting(state.runId, state.snapshot.getTenantId(), state.snapshot.getUserId());
        }
        try {
            state.pendings = this.store.pendings(state.runId);
        } catch (RuntimeException ex) {
            log.warn("resume entry: pending entries read failed runId={} (rejecting as unknown, no drive)", state.runId, ex);
            if (state.snapshot != null && RunSnapshot.isTerminal(state.snapshot.getStatus())) {
                reconcileTerminalFrameBestEffort(state.runId, "resume-pending-read-failed");
            }
            state.body.put("runId", state.runId);
            state.body.put("resumed", false);
            state.body.put("reason", "STATE_UNKNOWN");
            state.body.put("code", com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE);
            return new ResumeResult(Outcome.STATE_UNKNOWN, state.body);
        }
        state.body.put("runId", state.runId);
        state.body.put("sessionId", state.sessionId);
        state.body.put("statusBeforeResume", state.snapshot.getStatus());
        state.body.put("instanceId", this.store.instanceId());
        return null;
    }

    private ResumeResult checkResumeAdmission(ResumeState state, boolean forceTakeover) {
        ResumeResult result = cancelStateOutcome(state.runId, state.body);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = terminalResumeResult(state);
        if (result != null) {
            return result;
        }
        result = pendingSettlementWriteUnconfirmedResume(state);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = startReviewParkFailedResume(state);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = liveDriverResumeResult(state);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = runningResumeResult(state, forceTakeover);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = userDecisionResumeResult(state);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = providerResumeResult(state);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = unresolvedResumeResult(state);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = sessionGateResumeResult(state);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        result = authorityResumeResult(state);
        if (result != null) {
            return reconcileAdmissionFailure(state, result);
        }
        if (forceTakeover && RunSnapshot.RUNNING.equals(state.snapshot.getStatus())
                && !hasResumableToolFacts(state)) {
            log.warn("zombie takeover refused: stale RUNNING run has no provable inFlight/pending fact runId={} sessionId={} (converge as STATE_UNKNOWN, no rebuildWithoutTools/handoff)",
                    state.runId, state.sessionId);
            return reconcileAdmissionFailure(state, resumeStatusWriteRefused(state.runId, state.body));
        }
        return null;
    }

    private ResumeResult reconcileAdmissionFailure(ResumeState state, ResumeResult result) {
        if (state != null && state.snapshot != null && RunSnapshot.isTerminal(state.snapshot.getStatus())) {
            reconcileTerminalFrameBestEffort(state.runId, "resume-admission-failure:" + result.outcome());
        }
        return result;
    }

    private boolean isCrossIdentityTerminalRecovery(RunSnapshot snapshot) {
        TenantUser identity = RequestContextUtils.currentOrNull();
        return RunSnapshot.DONE.equals(snapshot.getStatus()) && identity != null
                && (ObjectUtils.notEqual(identity.tenantId(), snapshot.getTenantId())
                || ObjectUtils.notEqual(identity.userId(), snapshot.getUserId()));
    }

    private ResumeResult terminalResumeResult(ResumeState state) {
        if (!RunSnapshot.isTerminal(state.snapshot.getStatus())) {
            return null;
        }
        reconcileTerminalFrameBestEffort(state.runId, "resume-terminal:" + state.snapshot.getStatus());
        boolean cancelled = RunSnapshot.CANCELLED.equals(state.snapshot.getStatus());
        boolean done = RunSnapshot.DONE.equals(state.snapshot.getStatus());
        state.body.put("resumed", false);
        state.body.put("reason", cancelled ? "ALREADY_CANCELLED" : done ? "ALREADY_DONE" : "ALREADY_FAILED");
        if (done && this.chatService != null) {
            ResilientChatService.TerminalTranscriptRecovery recovery = this.chatService.recoverTerminalTranscript(
                    state.snapshot, () -> isTerminalRecoveryPurgeAllowed(state.sessionId));
            if (recovery.attempted()) {
                state.body.put("historyComplete", recovery.historyComplete());
                if (recovery.historyComplete()) {
                    state.body.put("resumed", true);
                    state.body.put("reason", "TRANSCRIPT_RECOVERED");
                }
            }
        }
        return new ResumeResult(cancelled ? Outcome.ALREADY_CANCELLED : Outcome.ALREADY_DONE, state.body);
    }

    private boolean isTerminalRecoveryPurgeAllowed(String sessionId) {
        if (this.sessionPurgeGuard == null) {
            return true;
        }
        try {
            return !this.sessionPurgeGuard.isArmed(sessionId);
        } catch (RuntimeException ex) {
            log.warn("terminal transcript recovery purge guard unreadable sessionId={} (fail-closed)", sessionId, ex);
            return false;
        }
    }

    private ResumeResult liveDriverResumeResult(ResumeState state) {
        String status = state.snapshot.getStatus();
        if (state.freshLease || state.lease == null || this.chatService == null
                || (!RunSnapshot.SUSPENDED.equals(status) && !RunSnapshot.RUNNING.equals(status))
                || !this.chatService.isDriving(state.runId)) {
            return null;
        }
        state.body.put("resumed", false);
        state.body.put("reason", "DRIVER_ALIVE_IN_PROCESS");
        state.body.put("driverAlive", true);
        state.body.put(LEASE_REARMED_KEY, true);
        log.info("resume reattached to live first-turn driver runId={} sessionId={} status={}",
                state.runId, state.sessionId, state.snapshot.getStatus());
        return new ResumeResult(Outcome.ALREADY_RUNNING, state.body);
    }

    private ResumeResult runningResumeResult(ResumeState state, boolean forceTakeover) {
        if (!RunSnapshot.RUNNING.equals(state.snapshot.getStatus())) {
            return null;
        }
        if (!forceTakeover) {
            state.body.put("resumed", false);
            state.body.put("reason", "ALREADY_RUNNING");
            return new ResumeResult(Outcome.ALREADY_RUNNING, state.body);
        }
        long activeAtMs = activeAtMs(state.snapshot);
        long zombieAgeMs = this.properties.getResume().getZombieAge().toMillis();
        long activeAgeMs = System.currentTimeMillis() - activeAtMs;
        boolean driverAlive = this.chatService != null && this.chatService.isDriving(state.runId);
        if (driverAlive && state.lease != null) {
            state.body.put("resumed", false);
            state.body.put("reason", "DRIVER_ALIVE_IN_PROCESS");
            state.body.put("driverAlive", true);
            state.body.put(LEASE_REARMED_KEY, true);
            log.warn("zombie takeover reclassified as lease reattach runId={} sessionId={}: this process still registers the driver (shared lease view; a new driver would double-drive) - reattaching to old driver (fresh={})",
                    state.runId, state.sessionId, state.freshLease);
            return new ResumeResult(Outcome.ALREADY_RUNNING, state.body);
        }
        ResumeResult denied = activityResumeResult(state, driverAlive, activeAtMs, activeAgeMs, zombieAgeMs);
        if (denied != null) {
            return denied;
        }
        if (!hasResumableToolFacts(state)) {
            return null;
        }
        log.warn("zombie run takeover runId={} sessionId={} inactive {}ms (snapshot {}ms / last business frame {}ms, threshold {})",
                state.runId, state.sessionId, System.currentTimeMillis() - activeAtMs,
                System.currentTimeMillis() - state.snapshot.getUpdatedAtMs(),
                System.currentTimeMillis() - this.store.lastActivityAtMs(state.runId),
                this.properties.getResume().getZombieAge());
        state.body.put("zombieTakeover", true);
        state.body.put("activeAtMs", activeAtMs);
        state.body.put("activeAgeMs", activeAgeMs);
        return null;
    }

    private static boolean hasResumableToolFacts(ResumeState state) {
        return CollectionUtils.isNotEmpty(state.snapshot.getInFlightToolCalls())
                || CollectionUtils.isNotEmpty(state.pendings);
    }

    private ResumeResult activityResumeResult(ResumeState state, boolean driverAlive, long activeAtMs,
                                              long activeAgeMs, long zombieAgeMs) {
        boolean activityAlive = activeAgeMs <= zombieAgeMs;
        if (!driverAlive && !activityAlive) {
            return null;
        }
        if (state.freshLease) {
            log.warn("zombie takeover recheck: live driver signs remain (driverAlive={} activeAgeMs={}), but this is a fresh acquire (fence advanced) with no local driver registration (cross-instance) - taking over runId={} sessionId={} (old writes fenced)",
                    driverAlive, activeAgeMs, state.runId, state.sessionId);
            return null;
        }
        state.body.put("resumed", false);
        if (driverAlive) {
            state.body.put("reason", "DRIVER_ALIVE_IN_PROCESS");
            state.body.put("driverAlive", true);
            log.warn("zombie takeover recheck denied runId={} sessionId={}: this process still registers the driver (no lease to reattach: lease=null; no state change) - not taking over",
                    state.runId, state.sessionId);
            return new ResumeResult(Outcome.ALREADY_RUNNING, state.body);
        }
        state.body.put("reason", "ACTIVITY_ADVANCED");
        state.body.put("activeAtMs", activeAtMs);
        state.body.put("activeAgeMs", activeAgeMs);
        log.warn("zombie takeover recheck denied runId={} sessionId={}: business activity advanced after the decision ({}ms <= threshold {}ms: original driver alive) - not taking over",
                state.runId, state.sessionId, activeAgeMs, zombieAgeMs);
        return new ResumeResult(Outcome.ALREADY_RUNNING, state.body);
    }

    private ResumeResult providerResumeResult(ResumeState state) {
        if (StringUtils.isBlank(state.snapshot.getModelId())) {
            return providerGone(state.runId, state.snapshot, "快照没有冻结模型名");
        }
        if (this.aiConfigService == null) {
            return null;
        }
        ResolvedIdentity identity = resolveForResume(state.runId,
                () -> this.aiConfigService.resolveChatTarget(state.snapshot.getProviderId(), state.snapshot.getModelId()),
                () -> this.aiConfigService.bindingState(state.snapshot.getProviderId(), state.snapshot.getModelId()));
        if (identity.unknown()) {
            return stateUnknown(state.runId, state.snapshot, identity.detail());
        }
        if (identity.target() == null) {
            return providerGone(state.runId, state.snapshot, "该 provider/模型此刻不可用");
        }
        return null;
    }

    private ResumeResult userDecisionResumeResult(ResumeState state) {
        Set<String> inFlightIds = state.snapshot.getInFlightToolCalls().stream()
                .map(PendingToolCall::getToolCallId)
                .collect(Collectors.toSet());
        boolean userDecision = state.pendings.stream()
                .filter(pending -> inFlightIds.contains(pending.getToolCallId()))
                .anyMatch(pending -> PendingToolCall.FRONTEND_CANCELLED.equals(pending.getStatus())
                        || PendingToolCall.REJECTED.equals(pending.getStatus()));
        if (!userDecision) {
            return null;
        }
        this.chatService.cancelParkedForDecision(state.runId);
        RunSnapshot latest = this.store.get(state.runId);
        if (latest != null && RunSnapshot.CANCELLED.equals(latest.getStatus())) {
            state.body.put("resumed", false);
            state.body.put("reason", "ALREADY_CANCELLED");
            return new ResumeResult(Outcome.ALREADY_CANCELLED, state.body);
        }
        return resumeStatusWriteRefused(state.runId, state.body);
    }

    private ResumeResult unresolvedResumeResult(ResumeState state) {
        List<PendingToolCall> unresolved = state.pendings.stream()
                .filter(pending -> PendingToolCall.PENDING.equals(pending.getStatus()))
                .filter(pending -> !PendingToolCall.KIND_BACKEND.equals(pending.getKind()))
                .toList();
        if (unresolved.isEmpty()) {
            return null;
        }
        state.body.put("resumed", false);
        state.body.put("reason", "PENDING_UNRESOLVED");
        state.body.put("unresolved", unresolved.stream().map(PendingToolCall::asMap).toList());
        return new ResumeResult(Outcome.PENDING_UNRESOLVED, state.body);
    }

    private ResumeResult sessionGateResumeResult(ResumeState state) {
        if (this.sessionGate == null) {
            return null;
        }
        SessionGate.Busy busy = this.sessionGate.acquire(state.sessionId, state.runId, state.gateToken);
        if (busy != null && ObjectUtils.notEqual(state.runId, busy.runId())) {
            state.body.put("resumed", false);
            state.body.put("reason", "SESSION_BUSY");
            state.body.put("heldBy", busy.runId());
            state.body.put("message", ReplyLanguage.of(RequestContextUtils.currentLocale()).isEnglish()
                    ? SESSION_BUSY_MESSAGE_EN : SESSION_BUSY_MESSAGE_ZH);
            log.info("resume deferred: session gate held by another run runId={} heldBy={} (decision stored; dispatcher retries bounded)",
                    state.runId, busy.runId());
            return new ResumeResult(Outcome.SESSION_BUSY, state.body);
        }
        state.gateHeld.set(true);
        state.gateSessionId = state.sessionId;
        return null;
    }

    private ResumeResult authorityResumeResult(ResumeState state) {
        LeaseService.LeaseAuthority authority = this.store.runLeaseAuthority(state.runId);
        if (authority == null || !authority.isReadOnly()) {
            return null;
        }
        state.body.put("resumed", false);
        state.body.put("reason", authority == LeaseService.LeaseAuthority.LOST ? "LEASE_HELD_ELSEWHERE"
                : "LEASE_UNAVAILABLE");
        state.body.put("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        log.warn("resume rejected: write authority {} runId={} (read-only recovery, no progress)", authority, state.runId);
        return new ResumeResult(authority == LeaseService.LeaseAuthority.LOST ? Outcome.LEASE_HELD_ELSEWHERE
                : Outcome.STATE_UNKNOWN, state.body);
    }

    private void restoreResumeHistory(ResumeState state) {
        AiContext context = AiContext.fromMap(state.snapshot.getContext());
        List<Message> loaded = new ArrayList<>(this.codec.deserializeAll(state.snapshot.getMessageJson()));
        boolean hadSystem = SystemMessages.leadingCount(loaded) > 0;
        TaskLookup lookup = null;
        if (loaded.stream().noneMatch(SystemMessages::isSystem)) {
            try {
                lookup = resolveTaskLookup(state, context);
            } catch (RuntimeException ex) {
                if (ex instanceof RunContextRefresher.TaskReadException taskRead) {
                    state.taskLookup = TaskLookup.unavailable(taskRead.taskId());
                }
                throw new AiStateUnavailableException(
                        "Authoritative SYSTEM is missing and reconstruction failed runId=" + state.runId
                                + " sessionId=" + state.sessionId, ex);
            }
        }
        state.history = restoreSystem(state.runId, state.sessionId, loaded, context, lookup);
        state.body.put("systemRestored", !hadSystem && SystemMessages.leadingCount(state.history) > 0);
        if (state.history != loaded) {
            state.snapshot.setMessageJson(this.codec.serializeAll(state.history));
        }
        state.nextHopContext = context;
        state.settledInBatch = new ArrayList<>(state.snapshot.getInFlightToolCalls().size());
    }

    private ResumeResult rebuildResumeTools(ResumeState state) {
        if (state.snapshot.getInFlightToolCalls().isEmpty()) {
            return rebuildWithoutTools(state);
        }
        AssistantMessage assistant = rebuildAssistant(state.snapshot);
        if (!hasAssistantToolCalls(state.history, assistant)) {
            state.history.add(assistant);
        }
        Prompt prompt = this.chatService.buildResumedPrompt(state.runId, state.sessionId,
                AiContext.fromMap(state.snapshot.getContext()), new ArrayList<>(state.history));
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        PendingToolCall haltedBy = null;
        try {
            for (PendingToolCall item : state.snapshot.getInFlightToolCalls()) {
                RebuildItem rebuilt = rebuildResumeTool(state, prompt, item, haltedBy);
                if (rebuilt.abort() != null) {
                    return rebuilt.abort();
                }
                if (rebuilt.response() != null) {
                    responses.add(rebuilt.response());
                }
                if (rebuilt.label() != null) {
                    state.rebuilt.add(rebuilt.label());
                }
                if (rebuilt.source() != null) {
                    state.settledInBatch.add(rebuilt.source());
                    if (this.toolCallingManager.isBatchHalted(rebuilt.source())) {
                        haltedBy = rebuilt.source();
                        log.warn("resume batch stops on first error runId={} upstream tool={} outcome={} code={}; remaining entries become SKIPPED",
                                state.runId, haltedBy.getName(), haltedBy.effectiveOutcome().wire(), haltedBy.effectiveCode());
                    }
                }
            }
        } finally {
            this.toolCallingManager.refreshSettledBatchTranscript(state.runId, assistant,
                    state.snapshot.getInFlightToolCalls());
        }
        return completeToolRebuild(state, responses);
    }

    private static boolean hasAssistantToolCalls(List<Message> history, AssistantMessage candidate) {
        if (candidate.getToolCalls().isEmpty()) {
            return false;
        }
        Set<String> candidateIds = candidate.getToolCalls().stream()
                .map(AssistantMessage.ToolCall::id)
                .collect(Collectors.toSet());
        for (Message message : history) {
            if (message instanceof AssistantMessage assistant && CollectionUtils.isNotEmpty(assistant.getToolCalls())
                    && assistant.getToolCalls().stream().map(AssistantMessage.ToolCall::id)
                    .collect(Collectors.toSet()).equals(candidateIds)) {
                return true;
            }
        }
        return false;
    }

    private RebuildItem rebuildResumeTool(ResumeState state, Prompt prompt, PendingToolCall item,
                                          PendingToolCall haltedBy) {
        PendingToolCall fresh = this.store.pending(state.runId, item.getToolCallId());
        PendingToolCall effective = ObjectUtils.getIfNull(fresh, item);
        if (haltedBy != null && isUnsettled(effective)) {
            return new RebuildItem(null, this.toolCallingManager.skipAsUpstreamFailed(state.runId, effective, haltedBy),
                    effective.getToolCallId() + ":" + PendingToolCall.SKIPPED + ":not-executed", null);
        }
        if (isKindMisapproved(effective)) {
            log.warn("resume found APPROVED+FRONTEND fake approval runId={} toolCallId={} name={} (blocked explicitly; no backend stub, no ledger)", state.runId,
                    effective.getToolCallId(), effective.getName());
        }
        ResumeResult cancel = cancelStateOutcome(state.runId, state.body);
        if (cancel != null) {
            return new RebuildItem(cancel, null, null, null);
        }
        String text;
        try {
            text = this.toolCallingManager.resolvePending(state.runId, prompt, effective);
        } catch (AiStateUnavailableException ex) {
            if (ObjectUtils.notEqual(com.example.configmgr.ai.tool.ToolOutcome.CODE_CREATE_TASK_TURN_LIMIT, effective.effectiveCode())) {
                throw ex;
            }
            log.warn("resume tool result emission unconfirmed; preserving suspended batch for retry runId={} toolCallId={}",
                    state.runId, effective.getToolCallId(), ex);
            state.body.put("resumed", false);
            state.body.put("reason", "TOOL_RESULT_EMISSION_UNAVAILABLE");
            state.body.put("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
            return new RebuildItem(new ResumeResult(Outcome.STATE_UNKNOWN, state.body), null, null, null);
        } catch (StreamViolationException ex) {
            if (!StreamViolationException.STATE_UNAVAILABLE.equals(ex.getCode())) {
                throw ex;
            }
            log.warn("cancel state unknown during resume rebuild, closing with UNKNOWN outcome runId={} toolCallId={}",
                    state.runId, effective.getToolCallId(), ex);
            return new RebuildItem(cancelUnknownOutcome(state.body), null, null, null);
        }
        cancel = cancelStateOutcome(state.runId, state.body);
        if (cancel != null) {
            return new RebuildItem(cancel, null, null, null);
        }
        PendingToolCall settled = this.store.pending(state.runId, effective.getToolCallId());
        PendingToolCall source = ObjectUtils.getIfNull(settled, effective);
        ToolResponseMessage.ToolResponse response = resumeToolResponse(effective, source, text);
        return new RebuildItem(null, response, settlementLabel(source), source);
    }

    private ToolResponseMessage.ToolResponse resumeToolResponse(PendingToolCall effective, PendingToolCall source,
                                                                String text) {
        ToolResultEnvelope envelope = ToolResultEnvelope.fromPending(source, effective.getArguments(), text);
        return new ToolResponseMessage.ToolResponse(effective.getToolCallId(), effective.getName(),
                envelope.toModelJson(this.limiter, effective.getName()));
    }

    private ResumeResult completeToolRebuild(ResumeState state, List<ToolResponseMessage.ToolResponse> responses) {
        boolean protectedSuspendedSource = isProtectedSuspendedSource(state.snapshot);
        state.nextHopContext = refreshRunContextAfterBatch(state, state.settledInBatch);
        HandoffAuthority authority = syncAuthorityForHandoff(state, state.nextHopContext);
        state.nextHopContext = authority.context();
        if (!authority.taskReadFailed()) {
            state.history = authority.taskLookup() == null
                    ? rewriteAuthoritativeSystem(state.history, state.nextHopContext, state.runId)
                    : rewriteAuthoritativeSystem(state.history, state.nextHopContext, state.runId,
                    authority.taskLookup());
        }
        state.history.add(ToolResponseMessage.builder().responses(responses).build());
        state.rebuiltToolTokens = responses.stream()
                .mapToInt(response -> ContextEstimator.estimate(response.responseData()))
                .sum();
        state.snapshot.setMessageJson(this.codec.serializeAll(state.history));
        state.snapshot.setContext(state.nextHopContext.toMap());
        state.snapshot.setInFlightToolCalls(new ArrayList<>());
        state.snapshot.setAssistantContent(null);
        state.snapshot.setStatus(RunSnapshot.RUNNING);
        markResumedByCurrentInstance(state);
        boolean written = protectedSuspendedSource
                ? this.store.isResumeRunningSavedUnlessCancelled(state.snapshot)
                : this.store.isStatusSavedUnlessCancelled(state.snapshot);
        if (!written) {
            log.info("post-rebuild RUNNING transition refused by write gate runId={} (cancel/authority recheck then close, no drive)",
                    state.runId);
            return resumeStatusWriteRefused(state.runId, state.body);
        }
        return null;
    }

    private void markResumedByCurrentInstance(ResumeState state) {
        List<String> resumedBy = new ArrayList<>(state.snapshot.getResumedBy());
        resumedBy.add(this.store.instanceId());
        state.snapshot.setResumedBy(resumedBy);
    }

    private ResumeResult rebuildWithoutTools(ResumeState state) {
        boolean protectedSuspendedSource = isProtectedSuspendedSource(state.snapshot);
        HandoffAuthority authority = syncAuthorityForHandoff(state, state.nextHopContext);
        state.nextHopContext = authority.context();
        List<Message> beforeRewrite = state.history;
        if (!authority.taskReadFailed()) {
            state.history = authority.taskLookup() == null
                    ? rewriteAuthoritativeSystem(state.history, state.nextHopContext, state.runId)
                    : rewriteAuthoritativeSystem(state.history, state.nextHopContext, state.runId,
                    authority.taskLookup());
        }
        state.snapshot.setContext(state.nextHopContext.toMap());
        if (state.history != beforeRewrite) {
            state.snapshot.setMessageJson(this.codec.serializeAll(state.history));
        }
        markResumedByCurrentInstance(state);
        state.snapshot.setStatus(RunSnapshot.RUNNING);
        boolean written = protectedSuspendedSource
                ? this.store.isResumeRunningSavedUnlessCancelled(state.snapshot)
                : this.store.isStatusSavedUnlessCancelled(state.snapshot);
        if (!written) {
            log.info("resume RUNNING transition refused by write gate runId={} (cancel/authority recheck then close, no drive)",
                    state.runId);
            return resumeStatusWriteRefused(state.runId, state.body);
        }
        return null;
    }

    private static boolean isProtectedSuspendedSource(RunSnapshot snapshot) {
        return snapshot != null && RunSnapshot.SUSPENDED.equals(snapshot.getStatus())
                && CollectionUtils.isNotEmpty(snapshot.getInFlightToolCalls());
    }

    private ResumeResult parkResumeIfDue(ResumeState state) {
        ResumeResult result = parkDefinitionForms(state);
        if (result != null) {
            return result;
        }
        result = parkImportForms(state);
        if (result != null) {
            return result;
        }
        return parkExportStart(state);
    }

    /**
     * 工具结算 pending 写入不可确认（预检失败/不可用写 pending 时状态设施不可用）的续跑收敛：
     * 只认恢复写入时置位的快照内部标记，在工具重建与模型交棒之前统一按 STATE_UNKNOWN 收口，
     * 保留原 pending/inFlight 的 PRECHECK_FAILED/PRECHECK_UNAVAILABLE 语义；正常挂起批不置位。
     */
    private ResumeResult pendingSettlementWriteUnconfirmedResume(ResumeState state) {
        if (state.snapshot == null || !state.snapshot.isPendingSettlementWriteUnconfirmed()) {
            return null;
        }
        if (state.nextHopContext == null) {
            state.nextHopContext = AiContext.fromMap(state.snapshot.getContext());
        }
        log.warn("pending settlement write unconfirmed; resume will not hand off to the model runId={} taskId={}",
                state.runId, state.nextHopContext.getTaskId());
        return parkFailedResume(state, null);
    }

    /**
     * 续跑在工具重建与驱动模型之前，只依据既有快照 {@code inFlightToolCalls} 与 pending 表识别
     * {@code start_review} 挂起失败：{@code inFlightToolCalls} 中 {@code start_review} 的 pending
     * 缺失/不可读或为 park-failed，或 pending 表存在 park-failed 条目，统一按 STATE_UNKNOWN 收口，
     * 不重新开放失败卡、不驱动模型；无 {@code start_review} 事实时返回 null 保持原恢复行为。
     * 在 RUNNING 准入判定之前调用，使后续可读 pending/inFlight 的失败轮严格 503 而不退化为 ALREADY_RUNNING。
     */
    private ResumeResult startReviewParkFailedResume(ResumeState state) {
        if (state.nextHopContext == null) {
            state.nextHopContext = AiContext.fromMap(state.snapshot.getContext());
        }
        for (PendingToolCall item : CollectionUtils.emptyIfNull(state.snapshot.getInFlightToolCalls())) {
            if (item == null || !AiToolNames.START_REVIEW.equals(item.getName())) {
                continue;
            }
            String toolCallId = item.getToolCallId();
            PendingToolCall effective = persistedPending(state.runId, toolCallId);
            if (effective == null) {
                log.warn("start_review persisted state could not be read; failing closed runId={} toolCallId={}",
                        state.runId, toolCallId);
                return parkFailedResume(state, null);
            }
            if (isParkFailedStartReview(effective)) {
                log.warn("start_review persisted park failure; resume will not hand off to the model runId={} taskId={}",
                        state.runId, state.nextHopContext.getTaskId());
                return parkFailedResume(state, null);
            }
        }
        for (PendingToolCall pending : CollectionUtils.emptyIfNull(state.pendings)) {
            if (isParkFailedStartReview(pending)) {
                log.warn("start_review persisted park failure found in pending table; resume will not hand off to the model runId={} taskId={} toolCallId={}",
                        state.runId, state.nextHopContext.getTaskId(), pending.getToolCallId());
                return parkFailedResume(state, null);
            }
        }
        return null;
    }

    private PendingToolCall persistedPending(String runId, String toolCallId) {
        if (StringUtils.isBlank(toolCallId)) {
            return null;
        }
        try {
            return this.store.pendingLenient(runId, toolCallId);
        } catch (RuntimeException ex) {
            log.warn("start_review persisted state could not be read runId={} toolCallId={}",
                    runId, toolCallId, ex);
            return null;
        }
    }

    private static boolean isParkFailedStartReview(PendingToolCall pending) {
        return pending != null && AiToolNames.START_REVIEW.equals(pending.getName())
                && PendingToolCall.BLOCKED.equals(pending.getStatus())
                && pending.effectiveOutcome() == ToolOutcome.FAILED
                && "HOST_FORM_PARK_FAILED".equals(pending.getCode());
    }

    private ResumeResult parkImportForms(ResumeState state) {
        String reason = null;
        if (this.importDefinitionSelectionForm != null) {
            try {
                if (this.importDefinitionSelectionForm.hasParkedSelectDefinitionsIfDue(state.runId,
                        state.nextHopContext, state.settledInBatch, state.history)) {
                    reason = "IMPORT_SELECT_SAVED_PRECHECK_PARKED";
                }
            } catch (HostFormParkFailedException ex) {
                return parkFailedResume(state, ex);
            }
        }
        if (reason == null && this.importPrepareForm != null
                && this.importPrepareForm.persistedParkFailed(state.runId, state.nextHopContext)) {
            log.warn("host start_precheck persisted park failure; resume will not hand off to the model runId={} taskId={}",
                    state.runId, state.nextHopContext.getTaskId());
            return parkFailedResume(state, null);
        }
        if (reason == null && this.importDefinitionSelectionForm != null
                && this.importDefinitionSelectionForm.hasParkedIfDue(state.runId, state.nextHopContext,
                state.settledInBatch, state.history)) {
            reason = "IMPORT_DEFINITION_FORM_PARKED";
        } else if (reason == null && this.importPrepareForm != null
                && !isTerminalUploadTask(state.nextHopContext)) {
            com.example.configmgr.ai.form.ImportPrepareForm.ParkResult park =
                    this.importPrepareForm.parkIfDueAtUpload(state.runId, state.nextHopContext, state.history);
            if (park == com.example.configmgr.ai.form.ImportPrepareForm.ParkResult.PARK_FAILED) {
                log.warn("host start_precheck park failed; resume will not hand off to the model runId={} taskId={}",
                        state.runId, state.nextHopContext.getTaskId());
                return parkFailedResume(state, null);
            }
            if (park == com.example.configmgr.ai.form.ImportPrepareForm.ParkResult.PARKED) {
                reason = "IMPORT_PRECHECK_CONFIRM_PARKED";
            }
        }
        if (reason == null) {
            return null;
        }
        state.body.put("resumed", false);
        state.body.put("reason", reason);
        state.body.put("taskId", state.nextHopContext.getTaskId());
        return new ResumeResult(Outcome.ACCEPTED, state.body);
    }

    /**
     * 导入准备卡挂起失败（{@code PARK_FAILED} 或受控 {@link HostFormParkFailedException}）的统一续跑收敛：
     * 保持/恢复 {@code SUSPENDED}（不得停在续跑中途写的 {@code RUNNING}），并返回
     * {@code STATE_UNKNOWN}（HTTP 503、{@code resumed=false}），不交棒模型。
     */
    private ResumeResult parkFailedResume(ResumeState state, HostFormParkFailedException failure) {
        if (failure != null) {
            log.warn("import host form park failed during resume; converge as STATE_UNKNOWN runId={} taskId={} form={}",
                    state.runId, failure.getTaskId(), failure.getForm(), failure);
        }
        state.body.put("taskId", state.nextHopContext.getTaskId());
        restoreSuspendedAfterParkFailure(state);
        ResumeResult result = resumeStatusWriteRefused(state.runId, state.body);
        if (result.outcome() == Outcome.STATE_UNKNOWN) {
            emitRecoverableUnknownForParkFailure(state);
        }
        return result;
    }

    /**
     * PARK_FAILED 收敛为 STATE_UNKNOWN 后，向当前/重挂订阅投递既有 recoverable-unknown 结局并收流；
     * 无订阅或无 emitter 时由 {@link SseChatEmitter#unresolvedEnding} 不产生任何错误事实，
     * 取消/已决路径不投递，重复 resume 由写出器的幂等标记抑制重复帧。
     */
    private void emitRecoverableUnknownForParkFailure(ResumeState state) {
        SseChatEmitter out = this.registry == null ? null : this.registry.find(state.runId);
        if (out == null) {
            return;
        }
        String sessionId = state.sessionId != null ? state.sessionId
                : state.snapshot == null ? null : state.snapshot.getSessionId();
        int attempts = state.snapshot == null ? 0 : state.snapshot.getAttempts();
        ResilientChatService.emitRecoverableUnknown(state.runId, sessionId, attempts, out);
    }

    private void restoreSuspendedAfterParkFailure(ResumeState state) {
        try {
            RunSnapshot snapshot = state.snapshot;
            if (snapshot == null || RunSnapshot.SUSPENDED.equals(snapshot.getStatus())
                    || RunSnapshot.isTerminal(snapshot.getStatus())) {
                return;
            }
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            boolean restored = this.store.isStatusSavedUnlessCancelled(snapshot);
            if (!restored) {
                log.warn("restore SUSPENDED after import host form park failure refused runId={}", state.runId);
            }
        } catch (RuntimeException ex) {
            log.warn("restore SUSPENDED after import host form park failure failed runId={}", state.runId, ex);
        }
    }

    private static boolean isTerminalUploadTask(AiContext context) {
        String status = context == null ? null : context.getTaskStatus();
        return Strings.CS.equals(status, com.example.configmgr.task.entity.Task.TaskStatus.COMPLETED.name())
                || Strings.CS.equals(status, com.example.configmgr.task.entity.Task.TaskStatus.FAILED.name())
                || Strings.CS.equals(status, com.example.configmgr.task.entity.Task.TaskStatus.CANCELLED.name());
    }

    private ResumeResult parkDefinitionForms(ResumeState state) {
        if (this.definitionSelectionForm == null) {
            return null;
        }
        String reason = null;
        if (this.definitionSelectionForm.hasParkedNavigateIfDue(state.runId, state.nextHopContext, state.settledInBatch,
                state.history)) {
            reason = "DEFINITION_NAVIGATE_PARKED";
        } else if (this.definitionSelectionForm.hasParkedSelectDefinitionsIfDue(state.runId, state.nextHopContext,
                state.settledInBatch, state.history)) {
            reason = "DEFINITION_SELECT_PARKED";
        } else if (this.definitionSelectionForm.hasParkedIfDue(state.runId, state.nextHopContext, state.settledInBatch,
                state.history)) {
            reason = "DEFINITION_FORM_PARKED";
        }
        if (reason == null) {
            return null;
        }
        state.body.put("resumed", false);
        state.body.put("reason", reason);
        state.body.put("taskId", state.nextHopContext.getTaskId());
        return new ResumeResult(Outcome.ACCEPTED, state.body);
    }

    private ResumeResult parkExportStart(ResumeState state) {
        com.example.configmgr.ai.form.ExportStartForm.ParkResult exportPark = this.exportStartForm == null
                ? com.example.configmgr.ai.form.ExportStartForm.ParkResult.NOT_DUE
                : this.exportStartForm.parkIfDueAtExportResult(state.runId, state.nextHopContext, state.history);
        if (exportPark == com.example.configmgr.ai.form.ExportStartForm.ParkResult.PARK_FAILED) {
            state.body.put("taskId", state.nextHopContext.getTaskId());
            log.warn("host start_export park failed; resume will not hand off to the model runId={} taskId={}", state.runId,
                    state.nextHopContext.getTaskId());
            return resumeStatusWriteRefused(state.runId, state.body);
        }
        if (exportPark == com.example.configmgr.ai.form.ExportStartForm.ParkResult.PARKED) {
            state.body.put("resumed", false);
            state.body.put("reason", "EXPORT_START_CONFIRM_PARKED");
            state.body.put("taskId", state.nextHopContext.getTaskId());
            return new ResumeResult(Outcome.ACCEPTED, state.body);
        }
        return null;
    }

    /**
     * 导出/预检固定成功收尾的唯一识别点：只认本次 {@code rebuildResumeTools} 的
     * {@code settledInBatch} 恰好一个成功宿主启动，且 {@code parkResumeIfDue} 没有产生新挂起。
     * 旧成功、失败/取消、缺失 finalFact、混合卡批均返回 null，继续原压缩/模型链路。
     */
    private String fixedLaunchSuccessText(ResumeState state) {
        if (CollectionUtils.size(state.settledInBatch) != 1) {
            return null;
        }
        PendingToolCall settled = state.settledInBatch.getFirst();
        if (!isSuccessfulHostLaunch(state.runId, settled)) {
            return null;
        }
        return hostLaunchFixedReply(settled.getName());
    }

    private boolean isSuccessfulHostLaunch(String runId, PendingToolCall pending) {
        if (pending == null || !pending.isHostIssued()
                || !HostLaunchFinalFact.isHostLaunchTool(pending.getName())
                || pending.effectiveOutcome() != ToolOutcome.OK) {
            return false;
        }
        boolean hostIdentity = AiToolNames.START_EXPORT.equals(pending.getName())
                ? ExportStartForm.isHostLaunchPending(this.store, runId, pending)
                : ImportPrepareForm.isHostPrecheckPending(this.store, runId, pending);
        if (!hostIdentity) {
            return false;
        }
        HostLaunchFinalFact fact;
        try {
            fact = HostLaunchFinalFact.fromPreflight(pending.getPreflight());
        } catch (RuntimeException ex) {
            log.warn("fixed launch success skipped: malformed finalFact runId={} toolCallId={}", runId,
                    pending.getToolCallId(), ex);
            return false;
        }
        if (fact == null || MapUtils.isEmpty(fact.target()) || !isMatchingHostFactSchema(pending.getName(), fact.target())) {
            return false;
        }
        Long taskId = ToolTargetResolver.taskIdOf(pending.getArguments());
        return taskId != null && Objects.equals(String.valueOf(taskId), String.valueOf(fact.target().get("taskId")));
    }

    private static boolean isMatchingHostFactSchema(String toolName, Map<String, Object> target) {
        if (AiToolNames.START_EXPORT.equals(toolName)) {
            return target.containsKey("conditions") && target.containsKey("conditionSummary");
        }
        return target.containsKey("mode") && target.containsKey("files") && target.containsKey("serverFiles");
    }

    static String hostLaunchFixedReply(String toolName) {
        boolean english = ReplyLanguage.of(RequestContextUtils.currentLocale()).isEnglish();
        if (AiToolNames.START_EXPORT.equals(toolName)) {
            return english ? HOST_EXPORT_SUCCESS_REPLY_EN : HOST_EXPORT_SUCCESS_REPLY_ZH;
        }
        if (AiToolNames.START_PRECHECK.equals(toolName)) {
            return english ? HOST_PRECHECK_SUCCESS_REPLY_EN : HOST_PRECHECK_SUCCESS_REPLY_ZH;
        }
        return null;
    }

    private ResumeResult compactResumeHistory(ResumeState state) {
        List<Message> rebuiltHistory = state.history;
        state.compaction = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            state.history = rebuiltHistory;
            MemoryWindowContext window = buildMemoryWindow(state);
            CompactionAttempt compacted = compactResumeAttempt(state, window, attempt);
            if (compacted.abort() != null) {
                return compacted.abort();
            }
            if (compacted.isRetry()) {
                continue;
            }
            state.compaction = compacted.compaction();
            return null;
        }
        log.warn("resume memory CAS remained contested runId={} sessionId={} (no driver handoff)", state.runId,
                state.sessionId);
        return resumeStatusWriteRefused(state.runId, state.body);
    }

    private MemoryWindowContext buildMemoryWindow(ResumeState state) {
        Set<String> protectedIds = new LinkedHashSet<>();
        for (PendingToolCall pending : this.store.pendingsLenient(state.runId)) {
            if (PendingToolCall.PENDING.equals(pending.getStatus())
                    || PendingToolCall.APPROVED.equals(pending.getStatus()) && !pending.isExecuted()) {
                protectedIds.add(pending.getToolCallId());
            }
        }
        Set<String> activeRunIds = new LinkedHashSet<>(this.store.activeRunIds(state.sessionId));
        activeRunIds.add(state.runId);
        MemoryWindowSnapshot snapshot = this.chatService == null ? null
                : this.chatService.memoryWindowSnapshot(state.sessionId);
        List<Message> input = state.history;
        if (snapshot != null) {
            List<Message> ownRun = state.history.stream()
                    .filter(message -> message.getMessageType() != MessageType.SYSTEM)
                    .toList();
            List<Message> merged = RunMemoryMerge.merge(snapshot.messages(), ownRun,
                    MemoryTurn.of(state.runId, state.snapshot.getCreatedAtMs()), true, 0, activeRunIds);
            input = new ArrayList<>();
            for (Message message : state.history) {
                if (message.getMessageType() == MessageType.SYSTEM) {
                    input.add(message);
                }
            }
            input.addAll(merged);
        }
        MemoryWindow.Budget budget = MemoryWindow.Budget.from(this.properties);
        MemoryWindow.Plan plan = MemoryWindow.plan(input, budget, activeRunIds);
        MemoryWindow.emit(state.runId, state.sessionId, plan, budget);
        state.history = plan.messages();
        return new MemoryWindowContext(protectedIds, activeRunIds, snapshot, plan);
    }

    private CompactionAttempt compactResumeAttempt(ResumeState state, MemoryWindowContext window, int attempt) {
        if (this.contextCompactor == null || state.history.isEmpty()) {
            return new CompactionAttempt(null, false, null);
        }
        CompactionPlanContext planned = planResumeCompaction(state, window);
        if (planned.plan() != null && planned.plan().isChanged()) {
            state.history = com.example.configmgr.ai.history.SyntheticMessages
                    .withoutCorrectionInstruction(planned.plan().messages());
            List<Message> memoryWindow = state.history.stream()
                    .filter(message -> message.getMessageType() != MessageType.SYSTEM)
                    .toList();
            if (!this.chatService.isMemoryWindowReplaced(state.runId, state.sessionId, memoryWindow, window.snapshot())) {
                if (log.isDebugEnabled()) {
                    log.debug("resume memory CAS conflict, rereading and rebuilding runId={} attempt={}",
                            state.runId, attempt + 1);
                }
                return new CompactionAttempt(null, true, null);
            }
            state.snapshot.setMessageJson(this.codec.serializeAll(state.history));
            if (!this.store.isStatusSavedUnlessCancelled(state.snapshot)) {
                log.info("compacted snapshot write refused by write gate runId={} (cancel/authority recheck then close, no drive)",
                        state.runId);
                return new CompactionAttempt(resumeStatusWriteRefused(state.runId, state.body), false, null);
            }
        }
        ContextCompactor.Outcome outcome = this.contextCompactor.commit(planned.request(), planned.plan());
        if (outcome.isChanged()) {
            state.body.put("contextCompaction", outcome.levelWire());
        } else {
            state.body.put("contextCompaction", "none");
            state.body.put("contextCompactionReason", outcome.reason());
        }
        return new CompactionAttempt(null, false, outcome);
    }

    private CompactionPlanContext planResumeCompaction(ResumeState state, MemoryWindowContext window) {
        TurnKeepalive keepalive = this.chatService == null || this.registry == null ? null
                : this.chatService.startKeepalive(state.runId, this.registry.of(state.runId),
                TurnKeepalive.PHASE_STREAMING, true);
        try {
            ContextState contextState = this.contextCompactor.readState(state.sessionId);
            List<Message> input = com.example.configmgr.ai.history.SyntheticMessages
                    .withoutCorrectionInstruction(state.history);
            int systemTokens = 0;
            for (Message message : input) {
                if (message.getMessageType() == MessageType.SYSTEM) {
                    systemTokens += ContextEstimator.estimate(message.getText());
                }
            }
            ProviderRuntime runtime = this.chatService == null ? null : this.chatService.runtimeForCompaction(state.runId);
            Runnable onSummaryStart = keepalive == null ? null : () -> keepalive.phase(TurnKeepalive.PHASE_COMPACTING);
            int maxOutput = Math.max(0, ObjectUtils.getIfNull(state.snapshot.getMaxTokens(), 0));
            ContextCompactor.Request request = new ContextCompactor.Request(state.sessionId, state.runId,
                    state.snapshot.getModelId(), state.snapshot.getProviderId(), input, contextState.usedTokens(),
                    contextState.completionTokens(), 0, state.rebuiltToolTokens, systemTokens,
                    this.chatService.disclosedToolTokens(state.nextHopContext), window.protectedIds(), runtime,
                    window.activeRunIds(), maxOutput, window.plan().stillOverBudget(), "resume",
                    ContextCompactor.lastToolCallId(input));
            ContextCompactor.Plan plan = this.contextCompactor.plan(request,
                    () -> this.store.touchBusinessActivity(state.runId, System.currentTimeMillis()), onSummaryStart);
            if (keepalive != null) {
                keepalive.phase(TurnKeepalive.PHASE_STREAMING);
            }
            return new CompactionPlanContext(request, plan);
        } finally {
            if (keepalive != null) {
                keepalive.close();
            }
        }
    }

    private ResumeResult completeResumeHandoff(ResumeState state) {
        state.body.put("resumed", true);
        state.body.put("rebuiltTools", state.rebuilt);
        state.body.put("promptMessageCount", state.history.size());
        state.body.put("promptRoles", state.history.stream().map(message -> message.getMessageType().name()).toList());
        state.body.put("resumedBy", this.store.instanceId());
        SseChatEmitter out = this.registry.of(state.runId);
        ResumeResult cancel = cancelStateOutcome(state.runId, state.body);
        if (cancel != null) {
            return cancel;
        }
        ResumeResult leaseDenied = handoffLeaseDenied(state);
        if (leaseDenied != null) {
            return leaseDenied;
        }
        emitResumeCompaction(state, out);
        List<Message> resumeHistory = state.history;
        final AiContext handoffContext = state.nextHopContext;
        final String fixedSuccessText = state.fixedSuccessText;
        try {
            this.suspendExecutor.execute(() -> driveResumedTask(state, handoffContext, resumeHistory, out, fixedSuccessText));
            state.handedOff = true;
        } catch (RejectedExecutionException ex) {
            state.body.put("resumed", false);
            state.body.put("reason", "SUSPEND_POOL_SATURATED");
            this.chatService.clearCompaction(state.runId);
            state.snapshot.setStatus(RunSnapshot.SUSPENDED);
            if (!this.store.isStatusSavedUnlessCancelled(state.snapshot)) {
                return resumeStatusWriteRefused(state.runId, state.body);
            }
            return new ResumeResult(Outcome.POOL_SATURATED, state.body);
        }
        return new ResumeResult(Outcome.ACCEPTED, state.body);
    }

    /**
     * 交棒前复核租约：LOST/UNAVAILABLE 都不提交驱动任务，避免在已丢租时产生新的外部副作用。
     */
    private ResumeResult handoffLeaseDenied(ResumeState state) {
        if (state.lease == null) {
            return null;
        }
        LeaseService leases = this.store.leaseService();
        LeaseService.Hold hold = leases == null ? LeaseService.Hold.UNAVAILABLE
                : leases.verifyHeld(state.lease.key(), state.lease.epoch(), state.lease.owner());
        if (hold == LeaseService.Hold.HELD) {
            return null;
        }
        state.body.put("resumed", false);
        if (hold == LeaseService.Hold.LOST) {
            state.body.put("reason", "LEASE_HELD_ELSEWHERE");
            return new ResumeResult(Outcome.LEASE_HELD_ELSEWHERE, state.body);
        }
        state.body.put("reason", "LEASE_UNAVAILABLE");
        state.body.put("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        return new ResumeResult(Outcome.STATE_UNKNOWN, state.body);
    }

    private void emitResumeCompaction(ResumeState state, SseChatEmitter out) {
        if (state.compaction == null || !state.compaction.isChanged() || !state.compaction.committed()) {
            return;
        }
        try {
            out.context(ContextCompactor.framePayload(state.compaction));
        } catch (RuntimeException ex) {
            log.warn("resume context frame send failed (ignored, resume unaffected) runId={}", state.runId, ex);
        }
        this.chatService.noteCompaction(state.runId, state.compaction.levelWire());
    }

    private void driveResumedTask(ResumeState state, AiContext handoffContext, List<Message> resumeHistory,
                                  SseChatEmitter out, String fixedSuccessText) {
        RunSnapshot snapshot = state.snapshot;
        if (!RunStore.isSnapshotContextValid(snapshot)) {
            log.error("resume drive refused: snapshot context is missing or invalid runId={}", state.runId);
            cleanupResumedTask(state);
            return;
        }
        try (RunContextScope.Scope ignored = RunContextScope.open(
                new TenantUser(snapshot.getTenantId(), snapshot.getUserId()), snapshot.getLanguage())) {
            try {
                if (StringUtils.isBlank(fixedSuccessText)) {
                    this.chatService.driveResumed(state.runId, state.sessionId, handoffContext, resumeHistory, out);
                } else {
                    this.chatService.driveResumed(state.runId, state.sessionId, handoffContext, resumeHistory, out,
                            fixedSuccessText);
                }
            } catch (Exception ex) {
                log.error("resume uncaught exception runId={}", state.runId, ex);
                markDriveFailure(snapshot, ex, out, message ->
                        emitFailureErrorUnlessArchived(out, ErrorCodes.AI_RESUME_FAILED, message));
            } finally {
                cleanupResumedTask(state);
            }
        }
    }

    private void cleanupResumedTask(ResumeState state) {
        removeResumedMutexQuietly(state);
        closeResumedRegistryQuietly(state);
        releaseResumedGateQuietly(state);
        clearResumedTraceQuietly(state);
    }

    private void removeResumedMutexQuietly(ResumeState state) {
        try {
            this.resuming.remove(state.resumeKey);
        } catch (RuntimeException ex) {
            log.warn("resume mutex cleanup failed runId={}", state.runId, ex);
        }
    }

    private void closeResumedRegistryQuietly(ResumeState state) {
        try {
            this.registry.close(state.runId);
        } catch (RuntimeException ex) {
            log.warn("resume registry close failed runId={}", state.runId, ex);
        }
    }

    private void releaseResumedGateQuietly(ResumeState state) {
        try {
            if (this.sessionGate != null && state.gateHeld.get()) {
                this.sessionGate.isReleased(state.sessionId, state.runId, state.gateToken);
                state.gateHeld.set(false);
            }
        } catch (RuntimeException ex) {
            log.warn("resume session gate release failed runId={}", state.runId, ex);
        }
    }

    private void clearResumedTraceQuietly(ResumeState state) {
        try {
            AiTrace.clear();
        } catch (RuntimeException ex) {
            log.warn("resume trace cleanup failed runId={}", state.runId, ex);
        }
    }

    private void finishResume(ResumeState state) {
        try {
            if (!state.handedOff) {
                this.resuming.remove(state.resumeKey);
            }
        } catch (RuntimeException ex) {
            log.warn("resume mutex cleanup failed runId={}", state.runId, ex);
        }
        try {
            if (!state.handedOff && this.sessionGate != null && state.gateHeld.getAndSet(false)
                    && state.gateSessionId != null) {
                this.sessionGate.isReleased(state.gateSessionId, state.runId, state.gateToken);
            }
        } catch (RuntimeException ex) {
            log.warn("resume session gate release failed runId={}", state.runId, ex);
        }
        try {
            AiTrace.clear();
        } catch (RuntimeException ex) {
            log.warn("resume trace cleanup failed runId={}", state.runId, ex);
        }
        if (state.identityScope != null) {
            try {
                state.identityScope.close();
            } catch (RuntimeException ex) {
                log.warn("resume identity close failed runId={}", state.runId, ex);
            }
        }
    }

    private record RebuildItem(ResumeResult abort, ToolResponseMessage.ToolResponse response, String label,
                               PendingToolCall source) {
    }

    private record MemoryWindowContext(Set<String> protectedIds, Set<String> activeRunIds,
                                       MemoryWindowSnapshot snapshot, MemoryWindow.Plan plan) {
    }

    private record CompactionPlanContext(ContextCompactor.Request request, ContextCompactor.Plan plan) {
    }

    private record CompactionAttempt(ResumeResult abort, boolean isRetry, ContextCompactor.Outcome compaction) {
    }

    private final class ResumeState {

        private final String runId;
        private final String resumeKey;
        private final LeaseService.Lease lease;
        private final boolean freshLease;
        private final String resumeReason;
        private final java.util.concurrent.atomic.AtomicBoolean gateHeld = new java.util.concurrent.atomic.AtomicBoolean();
        private final String gateToken = UUID.randomUUID().toString();
        private String gateSessionId;
        private RunContextScope.Scope identityScope;
        private RunSnapshot snapshot;
        private String sessionId;
        private List<PendingToolCall> pendings;
        private final Map<String, Object> body = new LinkedHashMap<>();
        private boolean handedOff;
        private List<Message> history;
        private AiContext nextHopContext;
        /**
         * 同操作任务读取快照（仅在本次续跑内复用；不持久化、不进 extra、不跨请求）。
         */
        private TaskLookup taskLookup;
        private List<PendingToolCall> settledInBatch;
        private String fixedSuccessText;
        private final List<String> rebuilt = new ArrayList<>();
        private int rebuiltToolTokens;
        private ContextCompactor.Outcome compaction;

        private ResumeState(String runId, String resumeKey, LeaseService.Lease lease, boolean freshLease,
                            String resumeReason) {
            this.runId = runId;
            this.resumeKey = resumeKey;
            this.lease = lease;
            this.freshLease = freshLease;
            this.resumeReason = resumeReason;
        }

    }

    /**
     * <b>续跑侧的批间上下文刷新</b>（本类唯一的刷新点）。
     *
     * <h2>为什么必须在续跑侧补这一刀</h2>
     * 首轮的刷新点在 {@code SpToolCallingManager} 执行循环的尾部。生产 {@code app.ai.park.enabled=true}
     * 时 {@code create_task} / {@code navigate_to} 都在<b>那个点之前</b>就挂起
     * （{@code RunParkedException} 直接结束这一轮），刷新一次都跑不到 —— 续跑随后拿请求边界的旧
     * {@link AiContext} 构造下一跳，于是导出工具（{@code start_export} 等）永远不披露。
     *
     * <h2>三条口径</h2>
     * <ol>
     * <li><b>整批结算之后才刷新</b>：入参是本批<b>已结算</b>的条目（结算后回读的真值）。逐条刷新会让
     * 同批后面的条目提前看到"刚刚才解锁"的披露面 = 批内扩权；</li>
     * <li><b>只认真实成功</b>：判据（工具名 + {@code outcome=OK}）全在
     * {@link RunContextRefresher#next}，本方法只负责"读快照 → 折 → 写回 → 重读"；</li>
     * <li><b>失败不打断</b>：任何异常只 WARN 并保留旧上下文 —— 刷新是"让下一跳更准"的增强，
     * 不是这一轮的判定面，绝不能因为一次读库失败让续跑失败。</li>
     * </ol>
     *
     * <p>写回之后<b>重新读快照</b>：下一跳用的必须是外置真值（与 {@code RunSnapshot#getContext()} 同一份），
     * 而不是本方法内存里那份推算结果 —— 写门拒写时两者会分叉，此处如实反映"存下去的"。
     *
     * <p><b>写回/重读失败的 fail-safe</b>：两步都单独捕获 {@code RuntimeException}（并且重读为空也算失败）：
     * 只 WARN、把 {@code snapshot} 的内存上下文<b>显式回滚到 before</b>、返回 {@code before}。理由是
     * 未经核实的写不得扩披露面（宁可下一跳不刷新），而 {@code setContext} 已经动过内存，不回滚就会
     * 出现"内存是新值、Redis 是旧值"的分叉（后续状态写还会顺手把新值写进去）。
     *
     * @param settled 本批已结算条目（含已终态复用、被跳过、被拒绝的；非刷新工具由判据自动忽略）
     * @return 下一跳应使用的上下文；无变化时返回旧值（同一份事实、不写库）
     */
    private AiContext persistRefreshedContext(String runId, RunSnapshot snapshot, AiContext before,
                                              AiContext current) {
        // ===== 写回 + 重读：任一步失败都只 WARN，并用<b>批首</b>上下文交棒 =====
        // fail-safe：<b>未经核实的写不得扩披露面</b>。刷新只是"让下一跳更准"的增强，若它能让续跑
        // 崩掉（Redis 抖一下整轮就死），或用一份没落成的上下文去披露新工具，都比"这一步没刷新"更糟。
        // snapshot 与落库是<b>同一份内存对象</b>：setContext 会先改内存，写失败后若不显式回滚，
        // 内存与持久态就各说一套（后续状态写还会把这份没落成的上下文顺手写进去）。
        Map<String, Object> beforeMap = before.toMap();
        try {
            snapshot.setContext(current.toMap());
            this.store.save(snapshot);
        } catch (RuntimeException ex) {
            snapshot.setContext(beforeMap);
            log.warn("post-batch context write-back failed, keeping old context (resume unaffected) runId={}", runId, ex);
            return before;
        }
        RunSnapshot fresh;
        try {
            fresh = this.store.get(runId);
        } catch (RuntimeException ex) {
            // 写可能成了、也可能没有（例如写门静默拒写）：读不到真值就不认这笔刷新
            snapshot.setContext(beforeMap);
            log.warn("post-batch context reread failed, handing off with batch-start context (resume unaffected) runId={}", runId, ex);
            return before;
        }
        if (fresh == null) {
            snapshot.setContext(beforeMap);
            log.warn("post-batch context reread empty, handing off with batch-start context (resume unaffected) runId={}", runId);
            return before;
        }
        AiContext reread = AiContext.fromMap(fresh.getContext());
        // 以重读真值为准回写内存：写门静默拒写时它等于 before（不扩披露面），内存也随之与持久态一致。
        snapshot.setContext(reread.toMap());
        log.info("run context refreshed after batch settlement runId={} page={} taskId={} taskType={} step={} status={}", runId,
                reread.getPage(), reread.getTaskId(), reread.getTaskType(), reread.getStep(), reread.getTaskStatus());
        return reread;
    }

    private AiContext refreshRunContextAfterBatch(ResumeState state, List<PendingToolCall> settled) {
        String runId = state.runId;
        RunSnapshot snapshot = state.snapshot;
        AiContext before = AiContext.fromMap(snapshot.getContext());
        if (CollectionUtils.isEmpty(settled)) {
            return before;
        }
        RunContextRefresher refresher = this.contextRefresher;
        if (refresher == null) {
            // 可观测性（不回退、不猜根因）：本批确有"能推进上下文"的结果，但装配里没有刷新器
            if (settled.stream().anyMatch(entry -> RunContextRefresher.isSupported(entry.getName()))) {
                log.warn("resume batch cannot refresh run context: RunContextRefresher not injected runId={} (next hop keeps request-boundary context; step tools may be undisclosed)", runId);
            }
            return before;
        }
        TaskLookup previousLookup = state.taskLookup;
        TaskLookup workingLookup = previousLookup;
        AiContext current = before;
        for (PendingToolCall entry : settled) {
            if (!RunContextRefresher.isSupported(entry.getName())) {
                continue;
            }
            BatchEntryRefresh updated = refreshBatchEntry(refresher, runId, entry, current, workingLookup);
            current = updated.context();
            workingLookup = updated.taskLookup();
        }
        if (workingLookup != null && workingLookup.isUnavailable()) {
            state.taskLookup = workingLookup;
            return before;
        }
        if (current.equals(before)) {
            state.taskLookup = workingLookup;
            return before;
        }
        AiContext persisted = persistRefreshedContext(runId, snapshot, before, current);
        state.taskLookup = persisted == before ? previousLookup : workingLookup;
        return persisted;
    }

    private BatchEntryRefresh refreshBatchEntry(RunContextRefresher refresher, String runId,
                                                PendingToolCall entry, AiContext current,
                                                TaskLookup workingLookup) {
        try {
            RunContextRefresher.ApplyResult applied = refresher.apply(runId, current, entry, workingLookup);
            if (applied.context() != null && applied.context().isPresent()) {
                current = applied.context().get();
            }
            if (applied.taskLookup() != null) {
                workingLookup = applied.taskLookup();
            }
        } catch (RunContextRefresher.TaskReadException ex) {
            if (current != null && Objects.equals(current.getTaskId(), ex.taskId())) {
                workingLookup = TaskLookup.unavailable(ex.taskId());
            }
            log.warn("post-batch context refresh task read failed, keeping old context (resume unaffected) runId={} tool={} taskId={}",
                    runId, entry.getName(), ex.taskId(), ex);
        } catch (RunContextRefresher.ExportFilterDraftWriteException ex) {
            current = ex.context();
            if (ex.taskLookup() != null) {
                workingLookup = ex.taskLookup();
            }
            log.warn("post-batch export filter draft write failed; keeping blocked context runId={} tool={}", runId,
                    entry.getName(), ex);
        } catch (RuntimeException ex) {
            // 保留旧上下文继续折下一条：一条读库失败不代表整批结果不可用
            log.warn("post-batch context refresh failed, keeping old context (resume unaffected) runId={} tool={}", runId,
                    entry.getName(), ex);
        }
        return new BatchEntryRefresh(current, workingLookup);
    }

    private record BatchEntryRefresh(AiContext context, TaskLookup taskLookup) {
    }

    /**
     * 续跑交棒前的<b>权威同步</b>（只作用于下一跳；批内结算用的 {@code context} 保持冻结）：
     * <ol>
     * <li>按 {@code taskId} 读 {@code TaskService} 的权威 {@code type / currentStep / status} ——
     * 挂起期内用户可以在向导里手动改步骤，而这类改动不产生任何"刷新类工具结算"；</li>
     * <li>用<b>最新</b>上下文经 {@link TaskSlotResolver#enrichWithTask(AiContext, TaskLookup)}
     * 重算 {@code extra[taskSlots]} —— 只读任务/工作区权威值，不解析自然语言。</li>
     * </ol>
     *
     * <p>任一步失败只 WARN 并保留旧值：这是"让下一跳更准"的增强，不是这一轮的判定面
     * （与 {@link #refreshRunContextAfterBatch} 同一 fail-safe 口径）。
     */
    private HandoffAuthority syncAuthorityForHandoff(ResumeState state, AiContext context) {
        String runId = state.runId;
        TaskLookup lookup;
        try {
            lookup = resolveTaskLookup(state, context);
        } catch (RuntimeException ex) {
            Long failedTaskId = ex instanceof RunContextRefresher.TaskReadException taskRead
                    ? taskRead.taskId() : context == null ? null : context.getTaskId();
            state.taskLookup = TaskLookup.unavailable(failedTaskId);
            log.warn("pre-handoff task read failed, keeping old context (resume unaffected) runId={}", runId, ex);
            return new HandoffAuthority(context, null, true);
        }
        if (lookup != null && lookup.isUnavailable()) {
            log.warn("pre-handoff task read unavailable from earlier failure, keeping old context (resume unaffected) runId={} taskId={}",
                    runId, lookup.taskId());
            return new HandoffAuthority(context, null, true);
        }
        AiContext synced = syncTaskBeforeHandoff(runId, context, lookup);
        AiContext withSlots = recomputeSlotsBeforeHandoff(state, synced);
        return new HandoffAuthority(withSlots, lookup, false);
    }

    /**
     * 同操作任务读取：已在本操作读过的同一任务直接复用，不重复查询。
     */
    private TaskLookup resolveTaskLookup(ResumeState state, AiContext context) {
        if (context == null || context.getTaskId() == null || context.getTaskId() <= 0L) {
            state.taskLookup = TaskLookup.notRequired();
            return state.taskLookup;
        }
        TaskLookup existing = state.taskLookup;
        if (existing != null && existing.isUnavailable() && existing.isForTask(context.getTaskId())) {
            return existing;
        }
        if (existing != null && existing.isForTask(context.getTaskId()) && !existing.isNotRequired()
                && !existing.isUnavailable()) {
            return existing;
        }
        TaskLookup lookup = null;
        if (this.contextRefresher != null) {
            lookup = this.contextRefresher.readTask(context);
        } else if (this.taskSlotResolver != null) {
            lookup = this.taskSlotResolver.readTask(context);
        }
        if (lookup != null) {
            state.taskLookup = lookup;
        }
        return lookup;
    }

    /**
     * 任务权威值的交棒前同步（读失败 = 保留旧值 + WARN，不阻断续跑）。
     */
    private AiContext syncTaskBeforeHandoff(String runId, AiContext context, TaskLookup lookup) {
        if (this.contextRefresher == null) {
            return context;
        }
        try {
            Optional<AiContext> next = lookup == null
                    ? this.contextRefresher.syncTask(context)
                    : this.contextRefresher.syncTask(context, lookup);
            return next.orElse(context);
        } catch (RuntimeException ex) {
            log.warn("pre-handoff task authority sync failed, keeping old context (resume unaffected) runId={}", runId, ex);
            return context;
        }
    }

    /**
     * 槽位重算（未注入解析器 = 不重算；异常 = 保留旧槽位 + WARN）。
     *
     * <p>自然语言不参与：{@link TaskSlotResolver} 只读任务条目/工作区结构化选择。
     */
    private AiContext recomputeSlotsBeforeHandoff(ResumeState state, AiContext context) {
        String runId = state.runId;
        if (this.taskSlotResolver == null) {
            return context;
        }
        try {
            TaskLookup lookup = state.taskLookup;
            boolean explicit = lookup != null && !lookup.isUnavailable()
                    && (lookup.isForTask(context.getTaskId())
                    || lookup.isNotRequired() && context.getTaskId() == null);
            AiContext enriched = explicit
                    ? this.taskSlotResolver.enrichWithTask(context, lookup)
                    : this.taskSlotResolver.enrich(context);
            return ObjectUtils.getIfNull(enriched, context);
        } catch (RuntimeException ex) {
            log.warn("pre-handoff task slot recompute failed, keeping old slots (resume unaffected) runId={}", runId, ex);
            return context;
        }
    }

    private record HandoffAuthority(AiContext context, TaskLookup taskLookup, boolean taskReadFailed) {
    }

    /**
     * 刷新交棒历史的唯一权威 SYSTEM，稳定核心与全部非 SYSTEM 对话事实保持原样。
     *
     * <p>当前协议结构有效时，只按最新披露替换 {@code capability_rules} 与 workspace 动态段。
     * 当前协议结构无效时，才按最新上下文与完整工具披露规则完整重建；不提供旧格式回退。
     * 重建异常或空文本直接失败，不得把无权威 SYSTEM 的历史交给模型。
     */
    private List<Message> rewriteAuthoritativeSystem(List<Message> history, AiContext context, String runId) {
        return rewriteAuthoritativeSystem(history, context, runId, null);
    }

    private List<Message> rewriteAuthoritativeSystem(List<Message> history, AiContext context, String runId,
                                                     TaskLookup lookup) {
        if (SystemMessages.leadingCount(history) == 0) {
            throw new AiStateUnavailableException("Authoritative SYSTEM is still missing after resume recovery runId=" + runId);
        }
        String capabilityRules = this.chatService.capabilityRulesText(context);
        String workspace = workspaceStateText(context, lookup);
        String rewritten = replaceDynamicSections(history.getFirst().getText(), capabilityRules, workspace);
        if (rewritten == null) {
            rewritten = systemPromptText(context, lookup);
        }
        if (StringUtils.isBlank(rewritten)) {
            throw new AiStateUnavailableException("Rebuilt authoritative SYSTEM is empty runId=" + runId);
        }
        if (rewritten.equals(history.getFirst().getText())) {
            return history;
        }
        List<Message> out = new ArrayList<>(history);
        out.set(0, new SystemMessage(rewritten));
        log.info("authoritative SYSTEM dynamic sections refreshed before handoff runId={} page={} taskId={} step={}", runId,
                context.getPage(), context.getTaskId(), context.getStep());
        return out;
    }

    /**
     * 只识别当前定界协议并替换动态段；返回 {@code null} 表示结构无效，调用方必须完整重建。
     * 不支持无工作区段、缺工具规则段、段不闭合、重复段或顺序错误的旧格式。
     */
    static String replaceDynamicSections(String systemText, String capabilityRules, String workspace) {
        if (systemText == null || capabilityRules == null || StringUtils.isBlank(workspace)) {
            return null;
        }
        DynamicSectionPositions positions = findDynamicSections(systemText);
        if (positions == null) {
            return null;
        }
        int workspaceEnd = positions.workspaceClose() + ContextBuilder.WORKSPACE_STATE_CLOSE.length();
        if (workspaceEnd < systemText.length() && systemText.charAt(workspaceEnd) == '\n') {
            workspaceEnd++;
        }
        String workspaceSection = Strings.CS.appendIfMissing(workspace, "\n");
        String rewritten = systemText.substring(0, positions.workspaceStart()) + workspaceSection
                + systemText.substring(workspaceEnd);
        int capabilityEnd = positions.capabilityClose() + PromptRulePacks.SECTION_CLOSE.length();
        rewritten = rewritten.substring(0, positions.capabilityStart()) + capabilityRules
                + rewritten.substring(capabilityEnd);
        return rewritten;
    }

    private static DynamicSectionPositions findDynamicSections(String systemText) {
        int workspaceStart = systemText.indexOf(ContextBuilder.WORKSPACE_SECTION_HEADING);
        int workspaceOpen = workspaceStart < 0 ? -1
                : systemText.indexOf(ContextBuilder.WORKSPACE_STATE_OPEN, workspaceStart);
        int workspaceClose = workspaceStart < 0 ? -1
                : systemText.indexOf(ContextBuilder.WORKSPACE_STATE_CLOSE, workspaceStart);
        if (!isWorkspaceStructureValid(systemText, workspaceStart, workspaceOpen, workspaceClose)) {
            return null;
        }
        int capabilityStart = systemText.indexOf(PromptRulePacks.SECTION_OPEN);
        int capabilityClose = capabilityStart < 0 ? -1
                : systemText.indexOf(PromptRulePacks.SECTION_CLOSE, capabilityStart);
        if (!isCapabilityStructureValid(systemText, workspaceStart, capabilityStart, capabilityClose)) {
            return null;
        }
        return new DynamicSectionPositions(workspaceStart, workspaceClose, capabilityStart, capabilityClose);
    }

    private static boolean isWorkspaceStructureValid(String systemText, int start, int open, int close) {
        return start >= 0 && open >= start && close >= open
                && start == systemText.lastIndexOf(ContextBuilder.WORKSPACE_SECTION_HEADING)
                && open == systemText.lastIndexOf(ContextBuilder.WORKSPACE_STATE_OPEN)
                && close == systemText.lastIndexOf(ContextBuilder.WORKSPACE_STATE_CLOSE);
    }

    private static boolean isCapabilityStructureValid(String systemText, int workspaceStart, int start, int close) {
        return start >= 0 && close >= start
                && start == systemText.lastIndexOf(PromptRulePacks.SECTION_OPEN)
                && close == systemText.lastIndexOf(PromptRulePacks.SECTION_CLOSE)
                && close + PromptRulePacks.SECTION_CLOSE.length() <= workspaceStart;
    }

    private record DynamicSectionPositions(int workspaceStart, int workspaceClose, int capabilityStart,
                                           int capabilityClose) {
    }

    /**
     * 驱动任务失败时落成 FAILED 终态，并清空未完成的工具调用。
     * 已经是终态的快照不覆盖；写终态失败只留 WARN，不把异常抛给已发出的终帧。
     *
     * <p>整段"读快照 → 判取消 → 写 FAILED → 发 error"在<b>同一把</b> per-run 监视器内，
     * 取消已先到（快照取消态 / 守卫拒写）时连失败终帧也不发 —— 否则一轮会同时出现
     * {@code error} 与 {@code done{cancelled:true}}。只在写快照时加锁不够：锁外发 error 仍可被
     * 取消的 done 插到前面。
     *
     * @param emitError 失败终帧的发送动作（在监视器内执行；调用方按旧口径决定是否发）
     */
    private void markDriveFailure(RunSnapshot snapshot, Exception ex, SseChatEmitter out, Consumer<String> emitError) {
        if (snapshot == null || snapshot.getRunId() == null) {
            if (emitError != null) {
                emitError.accept(failureMessageFor(ex));
            }
            return;
        }
        String runId = snapshot.getRunId();
        Object monitor = this.chatService == null ? null : this.chatService.finalizeMonitor(runId);
        if (monitor == null) {
            markDriveFailureLocked(snapshot, ex, out, emitError);
            return;
        }
        synchronized (monitor) {
            markDriveFailureLocked(snapshot, ex, out, emitError);
        }
    }

    private void markDriveFailureLocked(RunSnapshot snapshot, Exception ex, SseChatEmitter out, Consumer<String> emitError) {
        boolean providerGone = ex instanceof ProviderGoneException;
        String failureCode = providerGone ? ErrorCodes.AI_PROVIDER_GONE : ErrorCodes.AI_RESUME_FAILED;
        String failureMessage = failureMessageFor(ex);
        try {
            RunSnapshot latest = this.store.get(snapshot.getRunId());
            RunSnapshot target = ObjectUtils.getIfNull(latest, snapshot);
            if (RunSnapshot.isTerminal(target.getStatus())) {
                // 取消是终态里唯一"终帧归别人发"的一种；DONE/FAILED 维持旧口径（写终态失败照发 error）。
                boolean cancelled = RunSnapshot.CANCELLED.equals(target.getStatus()) || target.isCancelled();
                if (!cancelled && emitError != null) {
                    emitError.accept(failureMessage);
                }
                return;
            }
            List<Message> failureHistory = this.chatService == null ? null
                    : this.chatService.failureHistory(target, target.getAssistantContent(), "", failureCode, failureMessage);
            if (failureHistory != null) {
                target.setMessageJson(this.codec.serializeAll(failureHistory));
            }
            target.setStatus(RunSnapshot.FAILED);
            target.setError((providerGone ? "PROVIDER_GONE" : failureCode) + "：" + failureMessage);
            target.setInFlightToolCalls(new ArrayList<>());
            if (!this.store.isTerminalSavedUnlessCancelled(target)) {
                handleDriveFailureWriteRefused(snapshot.getRunId(), snapshot, out);
                return;
            }
            // F：终态出口的进程内清理（与 cancel/finish 同一个统一出口；幂等）。
            // 直接交出手里的终态快照：复读会按收尾线程身份拼键，身份不符时读不到 → RUN 绑定静默留存。
            if (this.chatService != null) {
                this.chatService.recordFailureTerminal(target, failureHistory);
                this.chatService.clearTerminalRunState(target.getRunId(), target);
            }
            if (emitError != null) {
                emitError.accept(failureMessage);
            }
        } catch (RuntimeException writeEx) {
            log.warn("resume failure terminal write failed runId={} (error frame still emitted; recovery relies on snapshot/lease)",
                    snapshot.getRunId(), writeEx);
            if (emitError != null) {
                emitError.accept(failureMessage);
            }
        }
    }

    /**
     * drive failure 写 FAILED 被拒后的权威状态分流（不还原历史原因）：取消态不发帧；
     * DONE/FAILED 走既有终帧对账；SUSPENDED/RUNNING/null/读异常走可恢复非归档未知结局。
     */
    private void handleDriveFailureWriteRefused(String runId, RunSnapshot snapshot, SseChatEmitter out) {
        RunSnapshot latest = readSnapshotAfterRefusal(runId);
        if (isDriveFailureCancelled(runId, latest)) {
            log.info("drive failure terminal write refused: authoritative snapshot cancelled runId={} (no error frame; cancel finalize owns terminal state/frame)",
                    runId);
            return;
        }
        if (latest != null && (RunSnapshot.DONE.equals(latest.getStatus())
                || RunSnapshot.FAILED.equals(latest.getStatus()))) {
            log.info("drive failure terminal write refused but authoritative snapshot is {} runId={} (reconciling existing terminal frame)",
                    latest.getStatus(), runId);
            reconcileTerminalFrameBestEffort(runId, "drive-failure-write-refused");
            return;
        }
        log.warn("drive failure terminal write refused runId={} authoritativeStatus={} (no cancel, no second write; recoverable unconfirmed ending)",
                runId, latest == null ? "unknown" : latest.getStatus());
        ResilientChatService.emitRecoverableUnknown(runId, snapshot.getSessionId(), snapshot.getAttempts(), out);
    }

    private RunSnapshot readSnapshotAfterRefusal(String runId) {
        try {
            return this.store.get(runId);
        } catch (RuntimeException ex) {
            log.warn("authoritative snapshot read failed after drive-failure write refusal runId={} (treating as unknown: no cancel, no second write)",
                    runId, ex);
            return null;
        }
    }

    private boolean isDriveFailureCancelled(String runId, RunSnapshot latest) {
        if (latest != null && (RunSnapshot.CANCELLED.equals(latest.getStatus()) || latest.isCancelled())) {
            return true;
        }
        try {
            return this.cancellations.cancelState(runId) == CancellationRegistry.CancelState.CANCELLED;
        } catch (RuntimeException ex) {
            log.warn("cancel state read failed after drive-failure write refusal runId={} (continuing as not cancelled)", runId, ex);
            return false;
        }
    }

    private String failureMessageFor(Exception ex) {
        return ex instanceof ProviderGoneException ? providerGoneMessage() : resumeFailedMessage();
    }

    /**
     * 续跑侧失败出口的<b>终帧幂等</b>（按<b>每次驱动</b>判）。
     *
     * <p>判据 = {@link SseChatEmitter#isTerminalFrameArchivedSinceDriveStart()}（本次驱动入口之后的
     * done/error），入口下界由 {@code ResilientChatService#driveResumed} 在驱动开始时记一次。
     * 这样"上一次续跑/重挂驱动留下的 error"不会把本次的失败终帧吞掉。
     *
     * <p><b>分工</b>：这是"读 → 判 → 发"的顺序优化；跨实例唯一性由
     * {@link RedisFrameStore#appendAndAllocateSeq} 的同一条 Lua 在 fence 校验后原子判定归档末帧，
     * 同终帧幂等回执、异终帧冲突、终后普通帧拒写。本类不增加锁或第二套终态。
     *
     * <p>判据不可知（{@code null}）⇒ <b>照发</b>：宁可多一条，也不能吞掉本次驱动唯一的失败终帧。
     */
    private void emitFailureErrorUnlessArchived(SseChatEmitter out, String code, String message) {
        Boolean archived = out.isTerminalFrameArchivedSinceDriveStart();
        if (BooleanUtils.isTrue(archived)) {
            if (log.isDebugEnabled()) {
                log.debug("failure terminal frame already archived for this drive, skipping duplicate error code={} (at most one per drive)", code);
            }
            return;
        }
        out.error(code, message);
    }

    /**
     * 续跑前的 <b>SYSTEM 恢复/重建</b>（续跑保 system 批）。
     *
     * <h2>为什么续跑必须先做这一步</h2>
     * 快照里的历史是"模型当时看到的那串消息"，但两条裁剪路径（窗口按 turn 淘汰、
     * 压缩按 turn 摘要/硬截断）会把<b>首段连同 SYSTEM 一起</b>吃掉：{@code ConversationTurns}
     * 把"第一条 user 之前的残留"归入第 0 段，而第 0 段正是系统消息所在。丢了 SYSTEM 之后续跑
     * 仍会成功发请求，只是人设、工作区约束与"外部文本是数据不是指令"的声明全部消失 ——
     * 静默降智，不是报错。
     *
     * <h2>三条规则</h2>
     * <ol>
     * <li>历史里已有 SYSTEM ⇒ <b>首条是唯一权威 SYSTEM</b>，完整保留其核心指令；其余 SYSTEM 不再挂回；</li>
     * <li>权威 SYSTEM 不在最前（例如被夹在历史中间）⇒ 移到最前，其余非 SYSTEM 历史顺序不变；</li>
     * <li>历史里完全没有 ⇒ 用 {@link ResilientChatService#systemPromptText(AiContext)} 按当前上下文与完整工具
     *     披露规则重建（与首轮同一个构造点）；重建异常或空文本直接抛出 {@link AiStateUnavailableException}，
     *     不得返回无权威 SYSTEM 的历史或继续模型调用。</li>
     * </ol>
     *
     * @return 恢复后的历史；无需改动时返回入参本身（保持"未改动即同引用"）
     */
    private SystemMessage rebuildSystemMessage(String runId, String sessionId, AiContext context,
                                               TaskLookup lookup) {
        String rebuiltText;
        try {
            rebuiltText = systemPromptText(context, lookup);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException(
                    "Authoritative SYSTEM is missing and reconstruction failed runId=" + runId + " sessionId=" + sessionId, ex);
        }
        if (StringUtils.isBlank(rebuiltText)) {
            throw new AiStateUnavailableException(
                    "Authoritative SYSTEM is missing and reconstruction returned empty runId=" + runId + " sessionId=" + sessionId);
        }
        log.warn("resume snapshot missing SYSTEM, rebuilt from current config runId={} sessionId={} (old window/compaction may have dropped the system part)", runId, sessionId);
        return new SystemMessage(rebuiltText);
    }

    private String systemPromptText(AiContext context, TaskLookup lookup) {
        if (this.chatService == null) {
            return null;
        }
        if (lookup == null || lookup.isNotRequired()) {
            return this.chatService.systemPromptText(context);
        }
        String text = this.chatService.systemPromptText(context, lookup);
        return text != null ? text : this.chatService.systemPromptText(context);
    }

    private String workspaceStateText(AiContext context, TaskLookup lookup) {
        if (this.chatService == null) {
            return null;
        }
        if (lookup == null || lookup.isNotRequired()) {
            return this.chatService.workspaceStateText(context);
        }
        String text = this.chatService.workspaceStateText(context, lookup);
        return text != null ? text : this.chatService.workspaceStateText(context);
    }

    private List<Message> restoreSystem(String runId, String sessionId, List<Message> loaded, AiContext context,
                                        TaskLookup lookup) {
        List<Message> systems = new ArrayList<>();
        List<Message> rest = new ArrayList<>(loaded.size());
        for (Message message : loaded) {
            if (SystemMessages.isSystem(message)) {
                systems.add(message);
            } else {
                rest.add(message);
            }
        }
        boolean wasLeading = systems.size() == SystemMessages.leadingCount(loaded);
        boolean rebuilt = false;
        if (systems.isEmpty()) {
            systems.add(rebuildSystemMessage(runId, sessionId, context, lookup));
            rebuilt = true;
        }
        if (wasLeading && !rebuilt && systems.size() == 1) {
            return loaded;
        }
        return SystemMessages.reattach(List.of(systems.getFirst()), rest);
    }

    /**
     * <b>取消收尾的窄入口</b>（写权限不可确认时的交棒目标，见 {@link CancelledRunFinalizer}）：
     * <b>只</b>把"已确认取消"的一轮收敛成终态，绝不发起模型/工具。
     *
     * <h2>与 {@code resumeInternal} 同一套准入（I-3）</h2>
     * <ol>
     * <li><b>进程内互斥</b>：与续跑共用 {@code resuming} 表 —— 同进程已有执行体在推进这一轮
     *     ⇒ {@link CancelFinalize#IN_PROGRESS}（交棒侧有界重试），绝不并发写/并发驱动；</li>
     * <li><b>会话门</b>：同 sessionId 单值门，带<b>一次性 token</b> 取、按同一 token 精确释放
     *     （与 {@code resumeInternal} 同形；首轮/交棒都不得误删别人的锁）。被别的轮占着 ⇒
     *     {@link CancelFinalize#SESSION_BUSY}；</li>
     * <li><b>跨实例续跑权</b>：{@code acquireRunLease}（生产 = 三键 {@code acquireFenced}）+
     *     {@code verifyHeld} 对 Redis 真值校验；别人持有/确定丢租 ⇒
     *     {@link CancelFinalize#LEASE_HELD_ELSEWHERE}，设施不可确认 ⇒ {@link CancelFinalize#UNAVAILABLE}。
     *     <b>不换 owner、不强行推进新 epoch、不释放调用方（原驱动）的租约</b>：{@code fresh=false}
     *     一律不释放。这里也不声称"隔离了原驱动"——同 owner 重入拿的是同一 epoch，隔离靠的是
     *     上面的 {@code resuming} 互斥与本进程的取消收尾监视器。</li>
     * </ol>
     *
     * <h2>终态与幂等（I-1 / I-2）</h2>
     * <ul>
     * <li>快照已是 <b>DONE/FAILED</b> ⇒ {@link CancelFinalize#ALREADY_TERMINAL}，<b>绝不改写</b>；</li>
     * <li>取消事实不成立而快照非终态 ⇒ {@link CancelFinalize#CANCEL_FACT_UNCONFIRMED}
     *     （不可知：交棒按有界重试，仍不驱动）；</li>
     * <li>幂等判据 = <b>归档里有没有终帧</b>（{@code cancelTerminalArchived}），不是快照状态：
     *     已归档 ⇒ {@code ALREADY_TERMINAL}（不重写、不重发）；未归档 ⇒ 调
     *     {@link ResilientChatService#cancelParked(String)} 补齐（快照已 CANCELLED 但 done 缺失的
     *     边界因此可恢复），收尾后再复核归档。</li>
     * </ul>
     */
    private record CancelAdmission(RunSnapshot snapshot, LeaseService.Lease lease, boolean fresh, CancelFinalize denied,
                                   boolean gateHeld, String gateSessionId) {

        private CancelAdmission(RunSnapshot snapshot, LeaseService.Lease lease, boolean fresh, CancelFinalize denied) {
            this(snapshot, lease, fresh, denied, false, null);
        }
    }

    private CancelAdmission prepareCancelAdmission(String runId, String gateToken) {
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot == null) {
            return new CancelAdmission(snapshot, null, false, CancelFinalize.NO_RUN);
        }
        if (RunSnapshot.isTerminal(snapshot.getStatus())
                && !RunSnapshot.CANCELLED.equals(snapshot.getStatus())) {
            // I-1：延迟交棒绝不能把 DONE/FAILED 改写成 CANCELLED
            return new CancelAdmission(snapshot, null, false, CancelFinalize.ALREADY_TERMINAL);
        }
        CancellationRegistry.CancelState state = this.cancellations.cancelState(runId);
        if (state == CancellationRegistry.CancelState.UNKNOWN) {
            return new CancelAdmission(snapshot, null, false, CancelFinalize.CANCEL_UNKNOWN);
        }
        if (state != CancellationRegistry.CancelState.CANCELLED) {
            // 取消事实此刻不可见 ⇒ 不可知。快照终态无可收尾（上面已返回），非终态交回
            // 交棒侧有界重试 —— 绝不因为"读到 NOT_CANCELLED"就驱动这一轮。
            return new CancelAdmission(snapshot, null, false, CancelFinalize.CANCEL_FACT_UNCONFIRMED);
        }
        // 幂等判据 = 归档里有没有终帧（不是快照状态：save 与 done 是两个存储）
        Boolean archived = this.chatService.isTerminalCancelArchived(runId);
        if (BooleanUtils.isTrue(archived)) {
            return new CancelAdmission(snapshot, null, false, CancelFinalize.ALREADY_TERMINAL);
        }
        return acquireCancelResources(runId, snapshot, gateToken);
    }

    private CancelAdmission acquireCancelResources(String runId, RunSnapshot snapshot, String gateToken) {
        boolean gateHeld = false;
        String gateSessionId = null;
        LeaseService.Lease lease = null;
        boolean fresh = false;
        LeaseService leases = this.store.leaseService();
        try {
            // 会话门（与 resumeInternal 同形：抢不到就不是这一拍的事）
            if (this.sessionGate != null) {
                SessionGate.Busy busy = this.sessionGate.acquire(snapshot.getSessionId(), runId, gateToken);
                if (busy != null && ObjectUtils.notEqual(runId, busy.runId())) {
                    log.info("cancel finalize deferred: session gate held by another run runId={} heldBy={} (handoff retries bounded)", runId,
                            busy.runId());
                    return new CancelAdmission(snapshot, null, false, CancelFinalize.SESSION_BUSY);
                }
                gateHeld = true;
                gateSessionId = snapshot.getSessionId();
            }
            if (leases == null) {
                return new CancelAdmission(snapshot, null, false, null, gateHeld, gateSessionId);
            }
            LeaseService.AcquireResult acquired = this.store.acquireRunLease(runId);
            if (acquired.outcome() == LeaseService.AcquireOutcome.ACQUIRED && acquired.lease() == null) {
                return new CancelAdmission(snapshot, null, false, CancelFinalize.UNAVAILABLE, gateHeld, gateSessionId);
            }
            lease = acquired.lease();
            fresh = acquired.created();
            if (acquired.outcome() == LeaseService.AcquireOutcome.HELD_ELSEWHERE) {
                return new CancelAdmission(snapshot, lease, fresh, CancelFinalize.LEASE_HELD_ELSEWHERE, gateHeld, gateSessionId);
            }
            if (acquired.outcome() == LeaseService.AcquireOutcome.UNAVAILABLE) {
                return new CancelAdmission(snapshot, lease, fresh, CancelFinalize.UNAVAILABLE, gateHeld, gateSessionId);
            }
            LeaseService.Hold hold = lease == null ? null : leases.verifyHeld(lease.key(), lease.epoch(), lease.owner());
            if (hold == LeaseService.Hold.LOST) {
                return new CancelAdmission(snapshot, lease, fresh, CancelFinalize.LEASE_HELD_ELSEWHERE, gateHeld, gateSessionId);
            }
            if (hold == LeaseService.Hold.UNAVAILABLE) {
                return new CancelAdmission(snapshot, lease, fresh, CancelFinalize.UNAVAILABLE, gateHeld, gateSessionId);
            }
            return new CancelAdmission(snapshot, lease, fresh, null, gateHeld, gateSessionId);
        } catch (RuntimeException ex) {
            releaseCancelResources(runId, gateToken, gateHeld, gateSessionId, leases, lease, fresh);
            throw ex;
        }
    }

    public CancelFinalize cancelConfirmed(String runId) {
        // 与续跑共用同一张进程内互斥表，键同口径（身份 + runId）：A 的取消收尾不得把 B 的同名轮次
        // 报成 IN_PROGRESS（那会让 B 的交棒链一直重试到预算耗尽）。
        String resumeKey = LocalRunKey.of(runId);
        if (this.resuming.putIfAbsent(resumeKey, Boolean.TRUE) != null) {
            log.info("cancel finalize deferred: an executor in this process is driving this run runId={} (handoff retries bounded)", runId);
            return CancelFinalize.IN_PROGRESS;
        }
        boolean gateHeld = false;
        RunContextScope.Scope identityScope = null;
        String gateSessionId = null;
        // 一次性 token：与续跑同纪律（首轮那条迟到 finally 的 token=runId 不会误删本持有者）。
        String gateToken = UUID.randomUUID().toString();
        LeaseService leases = this.store.leaseService();
        LeaseService.Lease lease = null;
        boolean fresh = false;
        try {
            CancelAdmission admission = prepareCancelAdmission(runId, gateToken);
            gateHeld = admission.gateHeld();
            gateSessionId = admission.gateSessionId();
            lease = admission.lease();
            fresh = admission.fresh();
            if (admission.denied() != null) {
                return admission.denied();
            }
            // 取消收尾由独立执行体（触发池/定时重试线程）接管：身份与语言只从本轮记录恢复。
            identityScope = RunContextScope.open(
                    new TenantUser(admission.snapshot().getTenantId(), admission.snapshot().getUserId()),
                    admission.snapshot().getLanguage());
            this.chatService.cancelParked(runId);
            Boolean after = this.chatService.isTerminalCancelArchived(runId);
            if (BooleanUtils.isTrue(after)) {
                return CancelFinalize.FINALIZED;
            }
            RunSnapshot latest = this.store.get(runId);
            if (latest != null && RunSnapshot.isTerminal(latest.getStatus())
                    && !RunSnapshot.CANCELLED.equals(latest.getStatus())) {
                // 并发方把它收成了 DONE/FAILED（合法终态）：没有终帧可补，也绝不改写
                return CancelFinalize.ALREADY_TERMINAL;
            }
            return CancelFinalize.PERSIST_DENIED;
        } catch (RuntimeException ex) {
            log.warn("cancel finalize execution failed runId={} (unsettled, left to bounded retry)", runId, ex);
            return CancelFinalize.PERSIST_DENIED;
        } finally {
            finishCancelConfirmed(runId, resumeKey, gateToken, gateHeld, gateSessionId, identityScope, leases, lease,
                    fresh);
        }
    }

    private void finishCancelConfirmed(String runId, String resumeKey, String gateToken, boolean gateHeld,
                                       String gateSessionId, RunContextScope.Scope identityScope, LeaseService leases, LeaseService.Lease lease,
                                       boolean fresh) {
        releaseCancelResources(runId, gateToken, gateHeld, gateSessionId, leases, lease, fresh);
        try {
            this.resuming.remove(resumeKey);
        } catch (RuntimeException ex) {
            log.warn("cancel finalize mutex cleanup failed runId={}", runId, ex);
        }
        if (identityScope != null) {
            try {
                identityScope.close();
            } catch (RuntimeException ex) {
                log.warn("cancel finalize identity close failed runId={}", runId, ex);
            }
        }
    }

    private void releaseCancelResources(String runId, String gateToken, boolean gateHeld, String gateSessionId,
                                        LeaseService leases, LeaseService.Lease lease, boolean fresh) {
        if (fresh && lease != null) {
            releaseQuietly(leases, lease);
        }
        if (gateHeld && gateSessionId != null && this.sessionGate != null) {
            try {
                this.sessionGate.isReleased(gateSessionId, runId, gateToken);
            } catch (RuntimeException ex) {
                log.warn("cancel finalize session gate release failed sessionId={} runId={}", gateSessionId, runId, ex);
            }
        }
    }

    private static void releaseQuietly(LeaseService leases, LeaseService.Lease lease) {
        try {
            leases.isReleased(lease);
        } catch (RuntimeException ex) {
            log.warn("cancel finalize lease release failed key={} epoch={}",
                    lease.key(), lease.epoch(), ex);
        }
    }

    /**
     * 续跑入口与每次工具派发前共用的取消门；null = 可以继续。
     */
    private ResumeResult cancelStateOutcome(String runId, Map<String, Object> body) {
        CancellationRegistry.CancelState state = this.cancellations.cancelState(runId);
        if (state == CancellationRegistry.CancelState.UNKNOWN) {
            return cancelUnknownOutcome(body);
        }
        if (state == CancellationRegistry.CancelState.CANCELLED) {
            this.chatService.cancelParked(runId);
            body.put("resumed", false);
            body.put("reason", "ALREADY_CANCELLED");
            return new ResumeResult(Outcome.ALREADY_CANCELLED, body);
        }
        return null;
    }

    /**
     * {@code UNKNOWN}（取消状态不可知）的<b>唯一</b> typed 结局（既有契约，未新增码）：
     * {@code CANCEL_STATE_UNKNOWN} + {@code reason=CANCEL_STATE_UNKNOWN} + {@code AI_REDIS_UNAVAILABLE}。
     *
     * <p>两个使用点共用同一份口径：①入口/逐条检查首次读到 {@code UNKNOWN}（{@link #cancelStateOutcome}）；
     * ②<b>认领前复核</b>读到 {@code UNKNOWN} 后抛出的既有 {@code STATE_UNAVAILABLE}（在重建循环里翻译）。
     * 两处必须逐字一致 —— 否则同一个"Redis 读抖动"会因落在窗口前/后而给出两种对外结局。
     */
    private ResumeResult cancelUnknownOutcome(Map<String, Object> body) {
        body.put("resumed", false);
        body.put("reason", "CANCEL_STATE_UNKNOWN");
        body.put("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        return new ResumeResult(Outcome.CANCEL_STATE_UNKNOWN, body);
    }

    /**
     * 续跑身份判据的<b>三态</b>：确定可用 / 确定不可用 / 此刻不可知。
     *
     * <p>
     * 第三态是 B2 修正的核心：配置读不到、或行在但 key 解不开，都属于"此刻不知道"，
     * 既不能放行（会让"答得出、存不下"的幽灵续跑跑起来），也<b>不能判死</b>
     * （一次读库抖动 ⇒ 永久 FAILED）。
     */
    private record ResolvedIdentity(AiConfigService.ChatTarget target, boolean unknown, String detail) {

        static ResolvedIdentity present(AiConfigService.ChatTarget target) {
            return new ResolvedIdentity(target, false, null);
        }

        static ResolvedIdentity absent() {
            return new ResolvedIdentity(null, false, null);
        }

        static ResolvedIdentity unknown(String detail) {
            return new ResolvedIdentity(null, true, detail);
        }

    }

    /**
     * 续跑身份解析：<b>硬否定（{@code PROVIDER_GONE}）之前必须先强制重载一次配置，且只有
     * "重载成功 + 仍为空 + 行级声明也没有"才算确定不可用</b>。
     *
     * <h2>为什么先刷新</h2>
     * {@code resolveChatTarget} 读的是<b>配置快照</b>，而快照只在版本变化时重载。跨实例场景里"另一个
     * 实例刚把 provider 写进共享库"与"本实例的快照还没看到"完全可能同时成立（run 40182796512 的
     * B/C 就是快照永久停在空列表）。此时按陈旧快照判 {@code PROVIDER_GONE} 是<b>把缓存陈旧当成端点消失</b>。
     *
     * <h2>为什么"刷新失败"不能算否</h2>
     * {@link AiConfigService#load()} 会吞掉读库异常（{@code /health}、{@code /chat} 不该因此 500），
     * 于是 {@code reload()} 在读库故障时<u>既不抛也不报</u>：调用方只看到"快照仍是旧的/空的"。
     * 如果据此判死，一次 Hikari 超时 / 迁移锁 / 只读切换就会把这一轮变成<b>永久 FAILED</b>
     * （硬否定会直接收敛成终态，所以这条区分是必需的）。
     * 因此这里用 {@link AiConfigService#reloadWithOutcome()} 拿"这次到底刷新成功没有"：
     * 不成功 ⇒ 第三态（{@code STATE_UNKNOWN}，快照保持原样，稍后重试）。
     *
     * <h2>为什么"行在但 key 解不开"也不能算否</h2>
     * {@code resolveChatTarget} 要求 key 可解析；KEK 缺失/轮换/密文损坏时它同样返回空，但端点并没有
     * 被删 —— 那种情形由 {@code binding}（{@link AiConfigService#bindingState(Long, String)} 的
     * {@code KEY_UNREADABLE}）识别为第三态。只有"行确实没了/停用了/模型下架/从未声明 key"
     * （{@code ABSENT}）才落 {@link #providerGone}。
     */
    private ResolvedIdentity resolveForResume(String runId,
                                              java.util.function.Supplier<java.util.Optional<AiConfigService.ChatTarget>> lookup,
                                              java.util.function.Supplier<AiConfigService.BindingState> binding) {
        java.util.Optional<AiConfigService.ChatTarget> cached;
        try {
            cached = lookup.get();
        } catch (RuntimeException ex) {
            log.warn("resume identity cached config read failed runId={} (treating as unknown)", runId, ex);
            return ResolvedIdentity.unknown("Failed to read configuration snapshot");
        }
        if (cached.isPresent()) {
            return ResolvedIdentity.present(cached.get());
        }
        return resolveAfterCacheMiss(runId, lookup, binding);
    }

    private ResolvedIdentity resolveAfterCacheMiss(String runId,
                                                   java.util.function.Supplier<java.util.Optional<AiConfigService.ChatTarget>> lookup,
                                                   java.util.function.Supplier<AiConfigService.BindingState> binding) {
        AiConfigService.ReloadResult reload;
        try {
            reload = this.aiConfigService.reloadWithOutcome();
        } catch (RuntimeException ex) {
            log.warn("resume identity config reload threw runId={} (treating as unknown; no death verdict, no terminal write)", runId, ex);
            return ResolvedIdentity.unknown("Configuration reload threw");
        }
        if (reload == null || !reload.ok()) {
            // reload == null = 替身没打桩/实现缺失：同样按"不可知"处理（宁可不判死）。
            log.warn("resume identity config reload unsuccessful runId={} (DB unavailable; treating as unknown; no death verdict)", runId);
            return ResolvedIdentity.unknown("Configuration snapshot refresh was unsuccessful");
        }
        java.util.Optional<AiConfigService.ChatTarget> refreshed;
        try {
            refreshed = lookup.get();
        } catch (RuntimeException ex) {
            log.warn("resume identity refreshed config read failed runId={} (treating as unknown)", runId, ex);
            return ResolvedIdentity.unknown("Failed to read refreshed configuration snapshot");
        }
        if (refreshed.isPresent()) {
            return ResolvedIdentity.present(refreshed.get());
        }
        AiConfigService.BindingState state;
        try {
            state = binding.get();
        } catch (RuntimeException ex) {
            log.warn("resume identity row-state read failed runId={} (treating as unknown)", runId, ex);
            return ResolvedIdentity.unknown("Row-level binding state is unreadable");
        }
        if (state == AiConfigService.BindingState.KEY_UNREADABLE) {
            return ResolvedIdentity.unknown("Provider/model remains configured, but its key is unavailable");
        }
        if (state == AiConfigService.BindingState.RESOLVED) {
            // 不应发生（行/模型/key 都就绪时解析不会为空）。宁可当"不可知"也不判死。
            log.warn("resume identity contradictory runId={} (row state=RESOLVED but resolution empty) - treating as unknown", runId);
            return ResolvedIdentity.unknown("Row-level binding state contradicts the empty resolution");
        }
        return ResolvedIdentity.absent();
    }

    /**
     * {@code STATE_UNKNOWN} 结局（B2 修正）：配置此刻<b>不可确认</b>，这一轮既不判死也不放行。
     *
     * <p>
     * 对外 503 + {@code reason=STATE_UNKNOWN, code=AI_REDIS_UNAVAILABLE}（与"待决条目读失败"、
     * "取消状态未知"同口径）；快照保持 {@code SUSPENDED}、<b>不写终态、不出业务终帧</b>
     * （出终帧就是判死）；只把"没人会再推进"的当前订阅收掉 —— 否则重挂会挂上一条永远不会再有帧的
     * 连接（服务端 emitter 无传输超时），客户端只能等自己的超时。
     */
    private ResumeResult stateUnknown(String runId, RunSnapshot snapshot, String detail) {
        log.warn("resume deferred: config state unconfirmed runId={} providerId={} model={} ({}): no death verdict, no terminal state/frame, snapshot stays {}; dispatcher/reattach retries later", runId, snapshot.getProviderId(), snapshot.getModelId(),
                detail, snapshot.getStatus());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("resumed", false);
        body.put("reason", "STATE_UNKNOWN");
        body.put("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        body.put("providerId", snapshot.getProviderId());
        body.put("modelId", snapshot.getModelId());
        releaseSubscriptionsWithoutFrame(runId);
        return new ResumeResult(Outcome.STATE_UNKNOWN, body);
    }

    /**
     * 只收掉这一轮<b>当下的订阅</b>（不置终态标志、不写终帧、不摘注册表条目）：
     * 与 park 的"挂起即断"同一条语义 —— 连接不再悬挂，归档里的帧不受影响，重挂仍可回放并重试。
     */
    private void releaseSubscriptionsWithoutFrame(String runId) {
        try {
            SseChatEmitter out = this.registry == null ? null : this.registry.find(runId);
            if (out != null) {
                out.completeSubscriptions();
            }
        } catch (RuntimeException ex) {
            log.warn("resume deferred stream close failed runId={}", runId, ex);
        }
    }

    /**
     * {@code PROVIDER_GONE} 结局（409 语义）：快照的 provider/model 此刻<b>确定</b>不可用，<b>不跨
     * provider、不换模型</b>续跑。
     *
     * <p>判据是<b>精确绑定</b>（{@code resolveChatTarget(providerId, modelId)}）：同名模型挂在
     * 别家不算数；env 合成行（无 providerId）退化为"该模型名是否仍可解析"。
     *
     * <p><b>只有"确定"才走到这里</b>（B2 修正）：调用方已确认①配置刷新成功、②行级状态为
     * {@code ABSENT}（行/模型不在、停用，或从未声明 key）。"刷新失败"或"key 解不开"
     * （{@code KEY_UNREADABLE}）走 {@link #stateUnknown}。
     *
     * <p><b>B1（run 40182796512）</b>：判到硬否定就必须收敛 —— 快照落 {@code FAILED} + 机器可读的
     * 终帧，而不是把这一轮留在 {@code SUSPENDED} 且"无人驱动、无帧可等"（客户端只能等到超时）。
     */
    private ResumeResult providerGone(String runId, RunSnapshot snapshot, String detail) {
        log.warn("resume rejected: snapshot provider/model unavailable runId={} providerId={} model={} ({})", runId,
                snapshot.getProviderId(), snapshot.getModelId(), detail);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resumed", false);
        body.put("reason", "PROVIDER_GONE");
        body.put("providerId", snapshot.getProviderId());
        body.put("modelId", snapshot.getModelId());
        String failureMessage = providerGoneMessage();
        body.put("message", failureMessage);
        convergeProviderGone(runId, snapshot, failureMessage);
        return new ResumeResult(Outcome.PROVIDER_GONE, body);
    }

    /**
     * {@code PROVIDER_GONE} 的终态收敛（B1）：<b>快照 FAILED + 机器可读终帧 + 收流</b>。
     *
     * <h2>为什么必须做（而不是只回 409）</h2>
     * 409 只回答<b>这一次</b>调用方；这一轮本身仍停在 {@code SUSPENDED}，条目已全部结算却没有任何
     * 驱动方 —— 后续重挂会挂上一条"不会再有帧"的连接（服务端用无传输超时的 emitter），客户端要么
     * 永久等待，要么等到自己的超时（实测 120s）。{@link ProviderGoneException} 的类注早已明确这条
     * 红线："必须落成明确终态，而不是只发一帧 error 就把快照留在非终态"。
     *
     * <p>
     * <b>只对"确定不可用"生效</b>：调用点只有本类的身份预检（精确绑定解析为空）。租约不可读 /
     * 状态未知 / 另一驱动方在跑，都<b>不</b>走这里 —— 那些是"此刻不知道"，不是"确定没了"：
     * 写终态与出终帧都会被 {@link RunStore#save} / {@code SseChatEmitter#emit} 的只读判据拦下
     * （见 {@code LeaseService.LeaseAuthority#isReadOnly()}），这里先显式跳过，避免"连接被收了但既无
     * 终帧也无终态"的半死形态。
     */
    private void convergeProviderGone(String runId, RunSnapshot snapshot, String failureMessage) {
        if (runId == null) {
            return;
        }
        // 与取消收尾共用同一把 per-run 监视器 —— "读快照判终态/取消 → 写 FAILED → 出 error 终帧"
        // 必须是一个原子段，否则取消可以落在判定与写终态之间，一轮出现两条终帧。
        Object monitor = this.chatService == null ? null : this.chatService.finalizeMonitor(runId);
        if (monitor == null) {
            convergeProviderGoneLocked(runId, snapshot, failureMessage);
            return;
        }
        synchronized (monitor) {
            convergeProviderGoneLocked(runId, snapshot, failureMessage);
        }
    }

    private void convergeProviderGoneLocked(String runId, RunSnapshot snapshot, String failureMessage) {
        try {
            LeaseService.LeaseAuthority authority = this.store.runLeaseAuthority(runId);
            if (authority != null && authority.isReadOnly()) {
                log.warn("resume hard negative not converged runId={}: write authority {} (lease lost/unconfirmed) - no terminal state/frame; new owner closes by the same rule", runId, authority);
                return;
            }
            RunSnapshot latest = this.store.get(runId);
            RunSnapshot target = ObjectUtils.getIfNull(latest, snapshot);
            if (target == null || RunSnapshot.isTerminal(target.getStatus())) {
                return;
            }
            boolean protectedSource = isProtectedSuspendedSource(target);
            settleProviderGoneTools(runId);
            List<Message> failureHistory = providerGoneFailureHistory(target, failureMessage);
            if (failureHistory != null) {
                target.setMessageJson(this.codec.serializeAll(failureHistory));
            }
            target.setStatus(RunSnapshot.FAILED);
            target.setError("PROVIDER_GONE：" + failureMessage);
            target.setInFlightToolCalls(new ArrayList<>());
            target.setAssistantContent(null);
            // 仅当前权威源确为受保护挂起轮时使用显式 provider-gone 意图；其它源状态走普通终态写。
            // 取消吸收、非法源/快照与陈旧 fence 仍由同一脚本拒绝。
            boolean written = protectedSource
                    ? this.store.isProviderGoneFailedSavedUnlessCancelled(target)
                    : this.store.isTerminalSavedUnlessCancelled(target);
            if (!written) {
                log.info("resume hard negative yields to cancel/fence/guard runId={} (no FAILED, no error frame)", runId);
                return;
            }
            // F：终态出口的进程内清理（幂等；失败只影响内存卫生）。
            // 直接交出刚写成 FAILED 的快照，避免按交棒/续跑线程身份复读时因归属不符而漏写完成态。
            if (this.chatService != null) {
                this.chatService.recordFailureTerminal(target, failureHistory);
                this.chatService.clearTerminalRunState(runId, target);
            }
            SseChatEmitter out = this.registry == null ? null : this.registry.of(runId);
            if (out == null) {
                return;
            }
            // 终帧幂等（与 fail/emptyReply/环外异常同一判据）—— 归档里已有终帧时不再补一条。
            emitFailureErrorUnlessArchived(out, ErrorCodes.AI_PROVIDER_GONE, failureMessage);
            this.registry.close(runId);
            log.info("resume hard negative converged runId={} status=FAILED code={} (reattach replays the terminal frame then closes)", runId,
                    ErrorCodes.AI_PROVIDER_GONE);
        } catch (RuntimeException ex) {
            log.warn("resume hard negative convergence failed runId={} (snapshot/frame not persisted; reattach or startup scan reconverges)", runId, ex);
        }
    }

    private void settleProviderGoneTools(String runId) {
        PendingToolCall upstream = new PendingToolCall();
        upstream.setName(ReplyLanguage.of(RequestContextUtils.currentLocale()).isEnglish()
                ? "Model endpoint" : "模型端点");
        upstream.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.FAILED.wire());
        upstream.setCode(ErrorCodes.AI_PROVIDER_GONE);
        for (PendingToolCall pending : this.store.pendingsLenient(runId)) {
            if (!isUnsettled(pending)) {
                continue;
            }
            try {
                // 与批次确定性失败同一条规则：未执行项落 SKIPPED、补 tool_result，不抹掉已有终态。
                this.toolCallingManager.skipAsUpstreamFailed(runId, pending, upstream);
            } catch (RuntimeException ex) {
                log.warn("provider-gone tool settlement failed runId={} toolCallId={}", runId,
                        pending.getToolCallId(), ex);
            }
        }
    }

    private List<Message> providerGoneFailureHistory(RunSnapshot target, String failureMessage) {
        List<Message> history = new ArrayList<>(this.codec.deserializeAll(target.getMessageJson()));
        if (CollectionUtils.isNotEmpty(target.getInFlightToolCalls())) {
            history.add(rebuildAssistant(target));
            List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
            for (PendingToolCall item : target.getInFlightToolCalls()) {
                PendingToolCall persisted = this.store.pending(target.getRunId(), item.getToolCallId());
                PendingToolCall source = ObjectUtils.getIfNull(persisted, item);
                responses.add(new ToolResponseMessage.ToolResponse(item.getToolCallId(), item.getName(),
                        ToolResultEnvelope.fromPending(source, item.getArguments(), source.getResultText())
                                .toModelJson(this.limiter, item.getName())));
            }
            history.add(ToolResponseMessage.builder().responses(responses).build());
        }
        target.setMessageJson(this.codec.serializeAll(history));
        return this.chatService == null ? history
                : this.chatService.failureHistory(target, target.getAssistantContent(), "",
                ErrorCodes.AI_PROVIDER_GONE, failureMessage);
    }

    /**
     * 用户面文案：与 409 同一句；en 走 {@code messages_en}，绝不回落到内部信息。
     */
    String providerGoneMessage() {
        String language = RequestContextUtils.currentLocale();
        if (!ReplyLanguage.of(language).isEnglish()) {
            return PROVIDER_GONE_MESSAGE;
        }
        if (this.messageSource != null) {
            try {
                return this.messageSource.getMessage("error." + ErrorCodes.AI_PROVIDER_GONE, null,
                        RequestContext.EN.equals(language) ? Locale.ENGLISH : Locale.SIMPLIFIED_CHINESE);
            } catch (NoSuchMessageException ex) {
                log.warn("messages_en missing error.{}, falling back to en whitelist", ErrorCodes.AI_PROVIDER_GONE, ex);
            }
        }
        return PROVIDER_GONE_MESSAGE_EN;
    }

    /**
     * 交棒后的存活判据：该轮快照仍存在且<b>非终态</b>。
     *
     * <p>与 {@code resuming} 表合用 = "本进程还有续跑任务在跑，且这一轮还没收尾"。读快照失败
     * （Redis 抖动）按"仍活着"处理：误判为假会提前放掉一个正在跑的轮的续跑权。
     *
     * <p><b>轻量状态口</b>：判据跑在续租线程上（默认每 {@code lease.renew-interval} 一拍），
     * 每次 {@code get} 都会把整份快照（含整窗 {@code messageJson}）反序列化成对象图，只为取一个
     * 状态串。这里统一走 {@link RunStore#isSnapshotNotTerminal(String, TenantUser)} —— 只读轻量状态键
     * （缺失才回退快照原文的顶层 {@code status}），口径不变：不存在/终态 ⇒ false；读失败 ⇒ true。
     *
     * <p><b>身份</b>：本判据在<b>续租线程</b>上执行（那里没有请求身份），因此必须把<b>记录身份</b>
     * 显式带进来；用线程身份读会因缺身份拼不出键 ⇒ 恒 {@code null} ⇒ 首拍即"驱动者已不在" ⇒
     * 主动还租、fence 不再推进（双驱动窗口）。
     */
    private boolean isSnapshotNotTerminal(String runId, TenantUser identity) {
        try {
            return this.store.isSnapshotNotTerminal(runId, identity);
        } catch (Exception ex) {
            log.warn("Failed to check snapshot terminal state runId={}; treating as not terminal", runId, ex);
            return true;
        }
    }

    /**
     * 结算标签：{@code <toolCallId>:<status>:<execution>}，其中 execution 取
     * {@code executed-here}（本次续跑真的执行了）、{@code reused(<实例>) }（复用他实例的执行结果）、
     * {@code not-executed}（未执行：放行前被取消/拒绝/超时/前端未回灌等）。
     */
    private String settlementLabel(PendingToolCall pending) {
        String execution;
        if (!pending.isExecuted()) {
            execution = "not-executed";
        } else if (this.store.instanceId().equals(pending.getExecutedBy())) {
            execution = "executed-here";
        } else {
            execution = "reused(" + pending.getExecutedBy() + ")";
        }
        return pending.getToolCallId() + ":" + pending.getStatus() + ":" + execution;
    }

    /**
     * 入口 kind 校验批（续跑假批准）：{@code APPROVED + FRONTEND} = 前端条目被写成了"已批准"
     * （错入口写入的假批准：APPROVED + FRONTEND）。结算由 {@link SpToolCallingManager#resolvePending} 落成
     * blocked；本谓词只用于在续跑日志里点名这一现场。
     */
    private static boolean isKindMisapproved(PendingToolCall pending) {
        return pending != null && PendingToolCall.APPROVED.equals(pending.getStatus())
                && PendingToolCall.KIND_FRONTEND.equals(pending.getKind());
    }

    /**
     * 停走级联时"仍未结算"的条目：未执行且状态仍是 {@code PENDING}（等外部输入/后端待执行）
     * 或 {@code APPROVED}（已放行未执行）。已执行/已有结论的条目不得被覆盖成 SKIPPED。
     */
    private static boolean isUnsettled(PendingToolCall pending) {
        if (pending == null || pending.isExecuted()) {
            return false;
        }
        String status = pending.getStatus();
        return PendingToolCall.PENDING.equals(status) || PendingToolCall.APPROVED.equals(status);
    }

    /**
     * 从快照重建挂起那一轮的 {@code assistant(tool_calls)}（顺序与 id/type/name/arguments 原样）。
     *
     * <p><b>推理元数据（通用协议）</b>：{@code assistantMetadata} 整份挂回消息 —— 它是挂起时上游
     * assistant 的 metadata 原文（{@code reasoningContent} 之外还可能有 {@code encrypted_content} /
     * {@code signature} / {@code thinking} 等厂商私有键）。这里<b>不解析、不筛选、不截断</b>：
     * 未知键必须一起过桥，否则"续跑"只在支持某一种推理字段的 provider 上成立。
     * {@code null} = 挂起时上游没有 metadata ⇒ 不写 metadata 键。
     *
     * <p>包级可见 + static：本方法不依赖任何字段，直接断言"metadata 与 tool_calls 全保真"比走完
     * 整条 resume 链更精确（整条链另有 {@code ResumeReasoningMetadataTest} 覆盖）。
     */
    static AssistantMessage rebuildAssistant(RunSnapshot snapshot) {
        List<AssistantMessage.ToolCall> calls = new ArrayList<>();
        for (PendingToolCall item : snapshot.getInFlightToolCalls()) {
            calls.add(new AssistantMessage.ToolCall(item.getToolCallId(),
                    ObjectUtils.getIfNull(item.getType(), "function"), item.getName(), item.getArguments()));
        }
        AssistantMessage.Builder builder = AssistantMessage.builder()
                .content(StringUtils.defaultString(snapshot.getAssistantContent()));
        Map<String, Object> metadata = snapshot.getAssistantMetadata();
        if (metadata != null) {
            builder.properties(metadata);
        }
        return builder.toolCalls(calls).build();
    }

    // ── 互斥：进程内表 + 续跑权租约（不再用 ai:resume:lock:） ──────
    //
    // 早期 acquireResumeLock/releaseResumeLock 用 SETNX 拿一把 ai:resume:lock:<runId>，
    // 释放是"GET → Java 比对 → DEL"：比对与删除之间锁可能已过期并被别的实例重抢，于是
    // 删掉别人的锁（同一缺陷族见 LeaseService 类注 L6）。互斥语义整体并入续跑权租约：
    //   · 跨实例 = ai:lease:run:<runId>（epoch 比对在 Lua 里原子完成）；
    //   · 同进程 = 上面这张 resuming 表（租约可重入，挡不住同进程的两次并发续跑）。
    // 全仓 grep 确认 ai:resume:lock: 无外部读者后才摘除（运维文档里的历史叙述保留）。

}
