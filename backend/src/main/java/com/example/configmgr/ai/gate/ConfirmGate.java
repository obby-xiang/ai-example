package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.web.ReviewSubmission;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.ReviewService;
import com.example.configmgr.ai.observe.AiTrace;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.recovery.ClaimToken;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.RecoveryChainType;
import com.example.configmgr.ai.recovery.RecoveryOfferResult;
import com.example.configmgr.ai.recovery.RecoveryWorkContext;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.recovery.RunClaimResult;
import com.example.configmgr.ai.recovery.TransitionOutcome;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.CancelledRunFinalizer;
import com.example.configmgr.ai.run.DispatchRetryBackoff;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ReplyLanguage;
import com.example.configmgr.ai.run.ResumeNotifyBus;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.tenant.LocalRunKey;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.SessionExpiredException;
import com.example.configmgr.common.SessionPurgedException;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 确认门状态机（S4.2 §2 {@code gate/ConfirmGate}）：放行 / 拒绝（原因回填）。
 *
 * <h2>结局</h2>
 * <ul>
 * <li><b>放行</b>：{@code POST /api/ai/confirm {approved:true}} → Redis 里
 * {@code status=APPROVED, executed=false} → 唤醒循环内的等待 → 由循环执行工具并记台账；</li>
 * <li><b>拒绝</b>：{@code status=REJECTED}，保留"用户拒绝 + 原因"作为决策事实，<b>不执行</b>；
 * 管理器结果边界以 CANCELLED 终止当前 run，拒绝文本不交给官方模型循环；</li>
 * <li><b>取消</b>：整轮被取消（{@code ai:cancel:{<tenantId>:<userId>}:run:<runId>}）→ {@code status=CANCELLED}，不执行。</li>
 * </ul>
 *
 * <h2>等待没有时限</h2>
 * 确定性操作（确认门）与等**人**的前端工具（{@code generative_form}，见
 * {@link #HUMAN_WAIT_FRONTEND_TOOLS}）的等待<b>不再有超时</b>：不再有 240s/120s 的死线，
 * 一直等到用户批准 / 拒绝 / 取消（前端另可 {@code cancelled=true} 放弃）。只有<b>其他前端工具</b>
 * （{@code navigate_to} 等即时执行类）保留 {@code app.ai.hitl.frontend-tool-timeout}（默认 120s）
 * 的后端回执兜底 —— 那等待的是机器回执，机器"不回"是故障，不能无限悬置。
 * 区分点只有一个：{@link #suspendWaitSeconds(PendingToolCall)}（返回 null = 不设上限）。
 * 等待期的时间不计入 {@code app.ai.resilience.total-budget}（人机预算分离，见
 * {@link ToolActivityBeacon#gateWaitMs}）。
 *
 * <h2>状态在哪、唤醒在哪（硬规范①）</h2>
 * 决策状态一律先写 Redis（{@link RunStore}），进程内的 {@link Latch} 只承担"唤醒"职责 ——
 * 因此跨进程决策（旧实例已死、新实例续跑）也能被可靠发现：等待循环在心跳节拍上重新读 Redis，
 * 而不是只等本地闸门。SP-02 §5.2 原文即"外部输入只写 Redis，再唤醒同进程的门"。
 * <b>S5c-6 补充</b>：三件事的次序固定为 <b>落库 → 发回执帧 → 唤醒</b>（且同一把锁内），
 * 否则被唤醒的等待方会先于回执帧产出"后果帧"（{@code tool_result} 等）。
 *
 * <h2>挂起期心跳保活（仅 park 关闭时）</h2>
 * 等待循环每 {@value #HEARTBEAT_SECONDS} 秒发一帧 {@code heartbeat}（带挂起种类与已等待秒数），
 * 只保活 SSE、进程信号与短租约，不续期 24 小时会话数据。
 * 心跳<b>不再携带</b>等待上限（确认门/表单卡没有到期时刻，前端据此不武装倒计时）。
 * <b>park 开启（生产）时没有等待线程</b>：请求帧公布 + 收流后本轮执行即结束，
 * 不心跳、不续租、不进看门狗；恢复由决策落库后的续跑负责。
 *
 * <h2>刷新恢复口径（L0，2026-10-21 用户直裁）</h2>
 * {@code saveSuspended} 把整批条目一起外置 ⇒「条目存在」不等于「卡已送达」。两条口径由此而定：
 * ①<b>发帧前先置位</b>（{@link RunStore#markRequestEmitted} 落 {@code req=true} + 时刻），
 * 前端刷新只为 {@code req=true} 的 {@code CONFIRM}/{@code FRONTEND} 条目建卡；
 * ②<b>已决则不补发</b>（{@link #reserveRequestSlot}）：条目在到达 {@code await} 前已被决策时，跳过请求帧
 * 与挂起断连、直接消费既有决策 —— 否则前端会把已收敛的卡瞬时复活再被收敛。实时路径（发帧与 handler）不受影响。
 * <b>C1</b>：park 开启时整批请求帧由 {@link #publishRequestsForParkedBatch} 一次公布
 * （逐条发会让 park 后的第二张卡永远没有请求帧，也就永远无法被决策驱动）。
 *
 * <h2>执行的幂等（SP-02 E2 语义）</h2>
 * 本类只负责"决策落库"，<b>不在</b>决策写入时执行工具 —— 执行与"已执行"标记的关系见
 * {@link RunStore#tryClaimExecution}：认领发生在执行<b>之前</b>且原子，从而消除
 * "执行完成才写标记 ⇒ 两个实例都执行一次"的重复执行窗口。
 *
 * <h2>前端工具回灌的两道附加闸门（DC-15）</h2>
 * <ul>
 * <li><b>结果复核</b>：认领了复核器的前端工具（{@link FrontendToolGuard#inspectResult}）在换状态
 * <b>之前</b>复核回灌内容；不合法即 {@link Outcome#REJECTED}（HTTP 400），
 * <b>状态不变</b>（仍 {@code PENDING}，可修正后重试）、不发帧、不唤醒 —— 一次不合法的提交
 * 不该把挂起消费掉，否则用户再没机会改对；</li>
 * <li><b>取消终态</b>：前端带 {@code cancelled=true} 回灌（用户关闭/放弃表单）⇒
 * {@link PendingToolCall#FRONTEND_CANCELLED}（明确终态，不是"未决悬置"），结局帧
 * {@code frontend_tool_result(outcome=cancelled)}；恢复准入随后终止当前 run，不再驱动模型。</li>
 * </ul>
 * 两道闸门都<b>按工具名自认领</b>（{@code supports}），本类对具体工具名零知识。
 *
 * <h2>续跑权 fencing</h2>
 * 多实例下"谁在等这张卡 / 谁能推进这一轮"必须有<b>跨进程</b>的答案，进程内的 {@code latches}
 * 与提交锁（{@link #submitLockFor(String)} 的 run 条带）都只是实例内事实。两条接线的落点：
 * <ul>
 * <li><b>等待方持租</b>（{@link #await}）：进入挂起等待即抢 {@code ai:lease:run:{<tenantId>:<userId>}:run:<runId>}，
 * 心跳按 {@code lease.renew-interval} 续租；决策到达时<b>交棒不释放</b>（原循环接手驱动），
 * 取消/中断/前端超时等"本轮不驱动"的出口才释放（epoch scoped，错 epoch 不删别人的租约）；</li>
 * <li><b>触发方抢租</b>（{@link #maybeTriggerResume}）：死卡兜底派发前先抢同一把租约，
 * 抢不到就<b>不派发</b>（{@code LEASE_HELD_ELSEWHERE}）+ 排一次延迟重试 —— 决策本身早已落库，
 * "续跑没派出去"不是请求失败；</li>
 * <li><b>决策 guard</b>（{@code ai:decided:} 的 {@code HSETNX}）：两个实例并发提交同一张卡时
 * 恰一个 {@code ACCEPTED}、恰一个 {@code DUPLICATE}、回执帧恰一次。</li>
 * </ul>
 * 无租约设施（轻装配/单测、无 Redis 的降级装配）时退回进程内互斥 + 原死卡兜底。
 */
@Slf4j
@Component
@DependsOn("aiModelExecutorShutdownLifecycle")
public class ConfirmGate {

    /**
     * 心跳与"跨进程决策发现"的节拍（秒）。
     */
    public static final int HEARTBEAT_SECONDS = 2;

    /**
     * 等**人**的前端工具名单（等待无上限；设计稿 §3.4 / §7-裁 1 选项 A）。
     *
     * <p>{@code generative_form} 等用户填表（DC-15 既有先例）。
     * 其余前端工具（{@code navigate_to} 等即时执行类）仍用
     * {@code app.ai.hitl.frontend-tool-timeout} 做机器回执兜底。
     */
    static final Set<String> HUMAN_WAIT_FRONTEND_TOOLS = Set.of(GenerativeFormRules.TOOL_NAME);

    private final RunStore store;

    private final RunRegistry registry;

    private final AiProperties properties;

    private final CancellationRegistry cancellations;

    private final ToolActivityBeacon beacon;

    /**
     * 前端工具的入参/回灌复核器（DC-15 安全闸；见 {@link FrontendToolGuard}）。
     * 没有声明复核器的工具（既有 6 个前端工具）行为一字不变 —— {@link #inspectResult} 直接放行。
     */
    private final List<FrontendToolGuard> frontendGuards;

    /**
     * 续跑服务的<b>惰性</b>引用（T3-6a 第 4 方案解环①）。
     *
     * <p>依赖环 {@code ConfirmGate → ResumeService → SpToolCallingManager → ConfirmGate} 在 R4 诊断里
     * 是硬事实，Spring 默认拒绝构造器环。故此处只持 {@link ObjectProvider}（与
     * {@code AiController} 同一先例），在<b>触发时</b>才 {@code getIfAvailable()} ——
     * 无 key 的降级装配下返回 null，本类静默跳过（AI 不可用时本就不存在续跑）。
     */
    private final ObjectProvider<ResumeService> resumeServiceProvider;

    /**
     * 续跑触发的<b>轻量执行器</b>（T3-6a / A9）。
     *
     * <p>为什么不能用 {@code suspendExecutor}：{@code ResumeService#resume} 内部
     * <b>还会再向 suspendExecutor 提交一次</b>（真正的驱动任务），在 suspendExecutor 的线程里
     * 再提交一次 = 嵌套占用，挂起池容量被同一次续跑吃掉两条线程，饱和时自锁。
     * 故触发动作由本执行器（短任务：一次 Redis 读 + 重建 + 转投）承载，HTTP 线程立即返回。
     */
    private final Executor resumeTriggerExecutor;

    /**
     * <b>本地键（身份 + runId + toolCallId）</b> → 进程内唤醒闸门（不承载状态）。
     *
     * <p>键里带身份：runId 不是跨身份唯一定性，toolCallId 也是模型给的、跨租户可能同形。按裸
     * {@code runId|toolCallId} 定键会让 A 的等待闸门让 B 被判成"本进程有人在等"
     * （B 的死卡兜底因此永不触发），B 的 {@code disarm}/{@code signal} 还会命中 A 的闸门。
     *
     * <p><b>F8</b>：闸门可以由 {@link #arm} 在 {@code suspended} 帧<b>之前</b>预登记 —— 帧一到前端
     * 用户就能点击，那条路径上的 {@code signal} 必须能找到闸门；{@link #await} 复用同一把
     * （{@code computeIfAbsent}），不再无条件新建（新建会丢掉预登记之后、等待之前发生的唤醒）。
     */
    private final Map<String, Latch> latches = new ConcurrentHashMap<>();

    /**
     * {@link #arm} 预登记、尚未被 {@link #await} 消费的键（{@link #disarm} 只回收这些，不误删他人的闸门）。
     */
    private final Set<String> armedKeys = ConcurrentHashMap.newKeySet();

    /**
     * 本地键（身份 + runId）→ 本批挂起的起点（{@link #arm} 置位、{@link #disarm} 清除）。
     *
     * <p>用途只有一个：{@code approval_decided.suspendMs}（挂起开始 → 决策）。为什么不落 Redis：
     * 它是<b>本实例视角</b>的时钟（谁驱动这一轮谁记），跨实例决策读不到时写 {@code -1} 而不是编一个数。
     */
    private final Map<String, Long> suspensionStartedAtMs = new ConcurrentHashMap<>();

    /**
     * 提交侧互斥的<b>条带数</b>（2 的幂 ⇒ 位与取模；64 条足以覆盖实例内并发，且<b>不按 run 建监视器</b>
     * —— 后者会随轮次数常驻增长，需要一套终态清理才能不泄漏）。
     */
    private static final int SUBMIT_LOCK_STRIPES = 64;

    /**
     * 提交侧的互斥（S5c-6）：<b>状态落库 → 发回执帧 → 唤醒</b>是一次不可分割的动作。
     *
     * <p>
     * 为什么必须有：唤醒一旦发出，等待方立刻会在"后果帧"（{@code tool_result} 等）里
     * 表达决策的结果 —— 若回执帧还没写出去，客户端就会先看到工具结局、后看到人的决策，
     * 极端调度下回执帧甚至落到 {@code done} 之后（违反"终帧之后不得再有帧"）。
     * 等待侧的 Redis 轮询也读同一把锁：否则"决策已落库、回执帧还没发"这一瞬间，
     * 跨进程轮询路径会把同一个窗口重新打开。
     *
     * <p><b>按 run 条带化</b>：一把<b>实例级</b>监视器会让所有 run 的决策/回灌/挂起
     * 生命周期切换互相排队，一次慢 Redis 往返会把无关 run 的决策一起堵住。
     * 按<b>裸 runId</b> 映射到同一条带（不掺线程身份，理由见 {@link #submitLockFor(String)}）：
     * <b>同一轮仍然完全串行</b>（所有 {@code synchronized} 点都走这同一个映射），不同 run 只在
     * 哈希碰撞时共享条带 —— 那只是串行化，不共享任何状态。条带是构造期分配的常量数组，
     * 没有"每 run 一个监视器"的常驻增长，因此不需要终态清理。
     */
    private final Object[] submitLocks = new Object[SUBMIT_LOCK_STRIPES];

    /**
     * 该轮的提交侧监视器（<b>唯一入口</b>）：<b>只按裸 runId</b> 取模。
     *
     * <p>为什么不能用 {@link LocalRunKey}（身份 + runId）：那把键要读<b>当前线程身份</b>，而进入
     * 这把锁的线程身份并不总相同（HTTP 线程带请求身份、池化/恢复线程可能没有，或作用域恰好没覆盖到）。
     * 一旦两条路径算出不同的条带，同一轮就会出现<b>两个 monitor</b> —— "落库 → 回执帧 → 唤醒"
     * 不再互斥（回执帧晚于唤醒、甚至落到 done 之后）。裸 runId 与身份无关：同一轮在任何线程、
     * 任何身份上下文里都落到同一个 monitor；不同身份的同名 runId 落同一 monitor 只是串行化，
     * 不共享任何状态（各自身份表/键族仍然分开）。
     */
    private Object submitLockFor(String runId) {
        int hash = ObjectUtils.hashCode(runId);
        return this.submitLocks[(hash & 0x7FFFFFFF) % SUBMIT_LOCK_STRIPES];
    }

    /**
     * 统一 per-run 重试周期注册表（键 = 身份 + runId，{@link LocalRunKey}）。
     *
     * <p>每个 {@link RetryCycle} 同时持有身份令牌、当前唯一所有者（NONE/LEASE/DISPATCH）、
     * dispatch 有界计数、lease 六拍进度、最后技术结局与最后已知快照状态，以及耗尽收流
     * 进行中的 per-cycle 完成闩锁。外部 {@code triggerResume(..., allowRetry=true)} 在
     * per-run 锁内按 run 单飞：当前 Cycle 活跃时返回 {@code IN_PROGRESS} 且不替换；仅
     * ending 等待完成、或已 exhausted/localSettled 的收尾窗口才可替换为新 Cycle。替换使旧
     * lease/dispatch 回调全部失效。内部回调绝不清零、替换或续命；正常完成、交棒或重试拒绝时
     * 立即从当前项移除，耗尽 Cycle 仅保留到中性降级收流 finally 完成。表容量上限
     * {@value #MAX_DISPATCH_RETRY_CYCLES}，满时优先淘汰已结算/无 claim/claim 过期项，否则淘汰最旧非 ending 项并 WARN。
     */
    private final Map<String, RetryCycle> dispatchRetries = new ConcurrentHashMap<>();

    /**
     * 重试周期当前所有者：同一 Cycle 内 lease 六拍与 dispatch 有界复核同一时刻只能有一个。
     */
    private enum RetryOwner {

        NONE,

        LEASE,

        DISPATCH

    }

    /**
     * 一次外部触发拥有的重试周期身份令牌及全部进度；所有回调捕获对象身份并核对注册表。
     */
    private static final class RetryCycle {

        private final String runId;

        private final String key;

        private final TenantUser identity;

        private final String cycleId;

        private final long generation;

        private RetryOwner owner = RetryOwner.NONE;

        private int dispatchAttempts;

        private int leaseAttempts;

        private String lastOutcome;

        private String lastStatus;

        private boolean exhausted;

        private boolean ending;

        private boolean endingHandled;

        private CountDownLatch endingDone;

        private int chainAttempt;

        private volatile long payloadRevision;

        private final long createdAtMs = System.currentTimeMillis();

        private volatile ClaimToken claimToken;

        private volatile RecoveryWorkContext workContext;

        private volatile boolean awaitingOutcome;

        private volatile boolean localSettled;

        private RetryCycle(String runId, String key, TenantUser identity) {
            this(runId, key, identity, java.util.UUID.randomUUID().toString(),
                    ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE >> 1));
        }

        private RetryCycle(String runId, String key, TenantUser identity, String cycleId, long generation) {
            this.runId = runId;
            this.key = key;
            this.identity = identity;
            this.cycleId = cycleId;
            this.generation = generation;
        }

    }

    /**
     * 续跑权租约设施。<b>可为 null</b>：轻装配/单测构造器不注入它 —— 此时走"无租约降级"：
     * 派发不带租约、由 {@code ResumeService} 的进程内互斥兜底
     * （单实例仍然正确；跨实例由 {@code RunStore} fence 写与认领兜底）。
     *
     * <p>与 {@code RunStore} 注入的是<b>同一个 bean</b>：fence 写（{@code RunStore#save}）读
     * {@code heldRunEpoch} 与本类抢/续/放操作的是同一份进程内视图。
     */
    private final LeaseService leaseService;

    /**
     * 时间型重试（dispatch / lease / park expiry）的共享 recovery work 队列；轻装配可为 null。
     */
    private final RecoveryWorkQueue recoveryWorkQueue;

    private final AtomicLong generationSeq = new AtomicLong(
            ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE >> 1));

    private final AtomicLong claimOwnerSeq = new AtomicLong();

    /**
     * 轻装配构造（6 参：单测等无续跑通路场景）：无续跑通路、无租约设施。
     */
    public ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties,
                       CancellationRegistry cancellations, ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards) {
        this(store, registry, properties, cancellations, beacon, frontendGuards, null, null, null, null);
    }

    /**
     * 轻装配构造（8 参）：有续跑通路、<b>无</b>租约设施 ⇒ 无租约降级
     * （派发走 {@code resume(runId)}，由 {@code ResumeService} 自抢或进程内互斥）。
     */
    public ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties,
                       CancellationRegistry cancellations, ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards,
                       ObjectProvider<ResumeService> resumeServiceProvider,
                       @Qualifier("aiResumeTrigger") Executor resumeTriggerExecutor) {
        this(store, registry, properties, cancellations, beacon, frontendGuards, resumeServiceProvider,
                resumeTriggerExecutor, null, null);
    }

    public ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties,
                       CancellationRegistry cancellations, ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards,
                       ObjectProvider<ResumeService> resumeServiceProvider,
                       @Qualifier("aiResumeTrigger") Executor resumeTriggerExecutor, LeaseService leaseService) {
        this(store, registry, properties, cancellations, beacon, frontendGuards, resumeServiceProvider,
                resumeTriggerExecutor, leaseService, null);
    }

    @Autowired
    public ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties,
                       CancellationRegistry cancellations, ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards,
                       ObjectProvider<ResumeService> resumeServiceProvider,
                       @Qualifier("aiResumeTrigger") Executor resumeTriggerExecutor, LeaseService leaseService,
                       @Qualifier("recoveryWorkQueue") RecoveryWorkQueue recoveryWorkQueue) {
        this.store = store;
        this.registry = registry;
        this.properties = properties;
        this.cancellations = cancellations;
        this.beacon = beacon;
        this.frontendGuards = List.copyOf(CollectionUtils.emptyIfNull(frontendGuards));
        this.resumeServiceProvider = resumeServiceProvider;
        this.resumeTriggerExecutor = resumeTriggerExecutor;
        this.leaseService = leaseService;
        this.recoveryWorkQueue = recoveryWorkQueue;
        for (int i = 0; i < SUBMIT_LOCK_STRIPES; i++) {
            this.submitLocks[i] = new Object();
        }
        if (recoveryWorkQueue != null) {
            recoveryWorkQueue.registerHandler(RecoveryChainType.CONFIRM_RETRY, this::handleConfirmWork);
            recoveryWorkQueue.registerHandler(RecoveryChainType.PARK_EXPIRY, this::handleParkWork);
        }
    }

    private ExportFilterDraftStore exportFilterDraftStore;

    private ToolPreflightService preflight;

    private ImportSubmissionService importSubmissions;

    @Autowired(required = false)
    public void setImportSubmissionService(ImportSubmissionService importSubmissions) {
        this.importSubmissions = importSubmissions;
    }

    @Autowired(required = false)
    public void setPreflight(ToolPreflightService preflight) {
        this.preflight = preflight;
    }

    private ReviewService reviewService;

    @Autowired(required = false)
    public void setReviewService(ReviewService reviewService) {
        this.reviewService = reviewService;
    }

    @Autowired(required = false)
    public void setExportFilterDraftStore(ExportFilterDraftStore draftStore) {
        this.exportFilterDraftStore = draftStore;
    }

    /**
     * 结算观测位（跨实例恰好一次的仲裁面）。null = 未注入（轻装配/单测）：每个发点各自发一行，
     * 与引入仲裁之前同形（单实例恒等价）。
     */
    private SettlementObservationStore settlementObservations;

    /**
     * 可选注入（观测面，不是判定面；缺失不影响任何决策语义）。
     */
    @Autowired(required = false)
    public void setSettlementObservationStore(SettlementObservationStore observations) {
        this.settlementObservations = observations;
    }

    /**
     * 取消收尾的交棒执行体（park 退出时"取消事实已成立、但本线程已无写权限"的接管者）。
     *
     * <p>{@code null} = 未注入（轻装配/单测）：行为与引入之前逐字同形 —— 只把本卡落 CANCELLED，
     * 整轮快照的终态仍由驱动线程随后的 {@code cancelTerminal} 负责。生产装配必有它
     * （{@link CancelledRunFinalizer} 是 {@code @Component}），于是"写权限不可确认"不再等于
     * "这一轮没人管"。
     */
    private CancelledRunFinalizer cancelFinalizer;

    @Autowired(required = false)
    private ResumeNotifyBus resumeNotifyBus;

    void setResumeNotifyBusForTest(ResumeNotifyBus bus) {
        this.resumeNotifyBus = bus;
    }

    private void markDecisionRecoveryDue(String runId) {
        this.store.markDecidedSuspendedRecoveryDue(sessionOf(runId), runId);
    }

    private void afterDecisionReceipt(String runId) {
        try {
            this.store.compensateIdentityRecoveryDue(runId);
        } catch (RuntimeException ex) {
            log.warn("identity recovery due compensation failed runId={} (decision and receipt remain successful)",
                    runId, ex);
        }
        publishResumeNotify(runId);
    }

    private void publishResumeNotify(String runId) {
        ResumeNotifyBus bus = this.resumeNotifyBus;
        if (bus == null) {
            return;
        }
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null) {
            log.warn("resume notify publish skipped (no explicit identity) runId={}", runId);
            return;
        }
        try {
            bus.publish(identity, runId);
        } catch (RuntimeException ex) {
            log.warn("resume notify publish failed runId={} (decision and receipt remain successful)", runId, ex);
        }
    }

    /**
     * 可选注入（取消收尾的接管通路；缺失时退化为"本线程负责收尾"的旧口径）。
     */
    @Autowired(required = false)
    public void setCancelFinalizer(CancelledRunFinalizer finalizer) {
        this.cancelFinalizer = finalizer;
    }

    /**
     * 实际使用的租约设施：构造参数优先，其次 {@code RunStore} 持有的那个。
     *
     * <p>为什么要兜底：Spring 路径两者是同一个 bean；但测试里 {@code RunStore} 替身可能装配了
     * 真实设施而 gate 用 8 参构造器构造（或反之）。以"同一份外置状态的持有者"为准可避免
     * "gate 抢到的 epoch 与 fence 写看到的 epoch 不是一回事"这种假绿。
     */
    private LeaseService leases() {
        return this.leaseService != null ? this.leaseService : this.store.leaseService();
    }

    /**
     * 确认门后台/用户决策再入点的会话主版本判定：仅 CURRENT 允许；缺失快照/非法/不可知一律 false。
     */
    private boolean isConversationVersionCurrent(RunSnapshot snapshot) {
        if (snapshot == null || snapshot.getTenantId() == null || snapshot.getUserId() == null) {
            return false;
        }
        try {
            this.store.requireCurrentConversationVersion(snapshot.getSessionId(), snapshot.getTenantId(),
                    snapshot.getUserId());
            return true;
        } catch (AiConversationVersionException | AiStateUnavailableException | SessionPurgedException
                 | SessionExpiredException | CodedIllegalArgumentException ex) {
            log.warn("confirm gate skipped: conversation version not current runId={} sessionId={}",
                    snapshot.getRunId(), snapshot.getSessionId(), ex);
            return false;
        } catch (RuntimeException ex) {
            log.warn("confirm gate skipped: conversation version evaluation failed runId={}",
                    snapshot.getRunId(), ex);
            return false;
        }
    }

    private boolean isConversationVersionCurrent(String runId) {
        if (StringUtils.isBlank(runId)) {
            return false;
        }
        RunSnapshot snapshot;
        try {
            snapshot = this.store.get(runId);
        } catch (RuntimeException ex) {
            log.warn("confirm gate skipped: snapshot read failed runId={} (no writes)", runId, ex);
            return false;
        }
        return isConversationVersionCurrent(snapshot);
    }

    /**
     * 外部触发版本门：保留缺失快照/读失败的既有只读拒绝口径（不创建共享链、不派发），
     * 其余非 CURRENT 一律跳过写入。
     */
    private ResumeTrigger conversationVersionTriggerRejection(String runId) {
        if (StringUtils.isBlank(runId)) {
            return ResumeTrigger.skipped("VERSION_NOT_CURRENT", null);
        }
        RunSnapshot snapshot;
        try {
            snapshot = this.store.get(runId);
        } catch (RuntimeException ex) {
            log.warn("confirm external trigger snapshot check failed (fail closed) runId={}", runId, ex);
            return ResumeTrigger.skipped("STATE_UNKNOWN", "快照不可确认");
        }
        if (snapshot == null) {
            return ResumeTrigger.skipped("SNAPSHOT_NOT_SUSPENDED", "快照不存在");
        }
        if (!isConversationVersionCurrent(snapshot)) {
            return ResumeTrigger.skipped("VERSION_NOT_CURRENT", null);
        }
        return null;
    }


    /**
     * 轮快照的 sessionId（追踪及用户读侧续期用；快照缺失返回 null，调用方据此跳过续期）。
     */
    private String snapshotSessionId(String runId) {
        try {
            RunSnapshot snapshot = this.store.get(runId);
            return snapshot == null ? null : snapshot.getSessionId();
        } catch (Exception ex) {
            log.warn(
                    "could not read sessionId from run snapshot runId={}", runId, ex);
            return null;
        }
    }

    /**
     * 前端工具回执等待上限（秒）：{@code app.ai.hitl.frontend-tool-timeout}（等机器，默认 120s）。
     *
     * <p>只供<b>即时执行类</b>前端工具（{@code navigate_to} 等）的后端回执兜底使用；
     * {@code generative_form} 与确认门<b>不读本键</b>（等待没有时限，见
     * {@link #suspendWaitSeconds(PendingToolCall)}）。这等待的是机器回执（秒级）而不是人的决策
     * （分钟级），台账里"回执没回来、结局未知"与"工具未执行"是两件事。
     */
    public int frontendToolTimeoutSeconds() {
        Duration timeout = this.properties.getHitl().getFrontendToolTimeout();
        return (int) Math.max(1, timeout.toSeconds());
    }

    /**
     * 该条目挂起等待的上限（秒）；<b>null = 不设上限</b>。
     *
     * <ul>
     * <li>确认门（{@link PendingToolCall#KIND_CONFIRM}）：等的是人的决策 ⇒ 无上限；</li>
     * <li>{@code generative_form}：等的是人 ⇒ 无上限
     * （与确认门同一路径，按<b>工具名</b>集合 {@link #HUMAN_WAIT_FRONTEND_TOOLS} 区分）；</li>
     * <li>其余前端工具：{@link #frontendToolTimeoutSeconds()}（默认 120s，等机器回执的兜底）。</li>
     * </ul>
     *
     * <p>等待上限只影响"什么时候系统收摊"，不影响"人还能不能提交"：无上限时唯一出口是人决策、
     * 取消或前端主动放弃（{@code cancelled=true}）。
     */
    public Integer suspendWaitSeconds(PendingToolCall pending) {
        if (pending == null || !PendingToolCall.KIND_FRONTEND.equals(pending.getKind())) {
            return null;
        }
        if (HUMAN_WAIT_FRONTEND_TOOLS.contains(pending.getName())) {
            return null;
        }
        return frontendToolTimeoutSeconds();
    }

    // ── 等待侧（在官方循环内阻塞） ──────────────────────────────────────────

    /**
     * 预登记闸门（F8）：在 {@code saveSuspended} / {@code suspended} 帧<b>之前</b>，把本批将进入等待的
     * 条目（{@code CONFIRM} 与 {@code FRONTEND}，两者都经 {@link #await} 登记闸门）先登记好。
     *
     * <p><b>为什么必须在帧之前</b>：挂起帧一到前端，确认卡就能被点击 —— 用户在"帧已到、等待还没进入"
     * 的窗口里提交决策时，若闸门尚未登记，{@code signal} 返回 false，死卡兜底会判定"本进程无人等待"
     * 并派发 {@code ResumeService.resume}，与原循环并发驱动同一轮（重复帧/settle/历史分叉）。
     *
     * <p><b>幂等</b>：同 key 多次 arm 复用同一把闸门（{@code computeIfAbsent}）—— 重复登记不能把
     * 已经发生的唤醒丢掉。未被 {@link #await} 消费的键由 {@link #disarm} 回收。
     */
    public void arm(String runId, List<String> toolCallIds) {
        if (runId == null || toolCallIds == null) {
            return;
        }
        // 挂起起点（AI 日志最小补齐批）：一批多卡时"挂起开始 → 每张卡决策"的间隔各不相同，
        // 而卡送达 → 决策（waitedMs）只覆盖单张卡。suspendMs 用它当减数。
        this.suspensionStartedAtMs.putIfAbsent(LocalRunKey.of(runId), System.currentTimeMillis());
        for (String toolCallId : toolCallIds) {
            if (toolCallId == null) {
                continue;
            }
            String key = key(runId, toolCallId);
            this.latches.computeIfAbsent(key, ignored -> new Latch());
            this.armedKeys.add(key);
        }
    }

    /**
     * 回收 {@link #arm} 预登记但<b>未进入等待</b>的闸门（异常/提前返回路径），防止
     * {@link #hasActiveLatch} 永远为真而不触发死卡兜底。
     *
     * <p><b>幂等</b>：键不存在、已被 {@link #await} 的 {@code finally} 消费、或从未 arm 过，都不报错也不
     * 误删 —— 只回收仍带"预登记"标记的键。
     */
    public void disarm(String runId, List<String> toolCallIds) {
        if (runId == null || toolCallIds == null) {
            return;
        }
        this.suspensionStartedAtMs.remove(LocalRunKey.of(runId));
        for (String toolCallId : toolCallIds) {
            if (toolCallId == null) {
                continue;
            }
            String key = key(runId, toolCallId);
            if (this.armedKeys.contains(key)) {
                // F8 收口（M1）：先摘闸门、后摘预登记标记。两步之间到达的 signal 会扑空（woke=false），
                // 交由死卡兜底续跑恢复；若反过来先摘标记，signal 会命中已无人接力的闸门 ⇒
                // woke=true 但无驱动，挂起永久卡死。残余窗口方向刻意选可恢复的一侧。
                Latch latch = this.latches.get(key);
                if (latch != null) {
                    this.latches.remove(key, latch);
                }
                this.armedKeys.remove(key);
            }
        }
    }

    /**
     * 本批请求帧是否会在执行循环之前被<b>整批</b>公布（= park 开启）。
     *
     * <p>帧序契约要求每张卡先 {@code tool_start} 再 {@code frontend_tool_request}/{@code confirm_request}。
     * 请求帧被前移时，{@code tool_start} 必须同样前移（见 {@code SpToolCallingManager}）；
     * 判定统一以本方法为准 —— 单一事实源就是 {@link #publishRequestsForParkedBatch} 的同一条件，
     * 避免"管理器自己的 properties 实例"与闸门的实例不一致时帧序错位。
     */
    public boolean canPublishRequestsAheadOfLoop() {
        return this.properties.getPark().isEnabled();
    }

    /**
     * <b>C1：park 前把本批每张卡的请求帧都公布出去</b>。
     *
     * <p>缺陷形态：帧原本是在各卡的 {@code await} 里<b>逐条</b>发的，而 park 让第一张卡的
     * {@code await} 直接结束本次执行 —— 第二张卡既没发过请求帧、也没置 {@code req}，
     * 前端永远看不到它，即便它被决策也无从驱动（"批准了却卡死"）。
     *
     * <p>因此 {@code SpToolCallingManager} 在 {@code suspended} 帧之后、执行循环之前调用本方法：
     * 对每个仍 {@code PENDING} 的 {@code CONFIRM}/{@code FRONTEND} 条目<b>先置 {@code req} 再发帧</b>
     * （与 {@link #reserveRequestSlot} 同序、同一把提交锁），并在内存副本上置 {@code req}
     * —— 随后 {@code await} 看到 {@code req} 已置就不再重复发帧（见 {@code await} 的 {@code prePublished}）。
     *
     * <p>已决条目<b>不补发</b>：{@code markRequestEmitted} 之前的重判与 {@code await} 的 L0 口径一致，
     * 避免把已收敛的卡瞬时复活。幂等：{@code req} 已置的条目直接跳过。
     */
    public void publishRequestsForParkedBatch(String runId, List<PendingToolCall> pendings) {
        if (runId == null || CollectionUtils.isEmpty(pendings)
                || !this.properties.getPark().isEnabled()) {
            return;
        }
        SseChatEmitter out = this.registry.of(runId);
        for (PendingToolCall pending : pendings) {
            boolean confirm = PendingToolCall.KIND_CONFIRM.equals(pending.getKind());
            if (!confirm && !PendingToolCall.KIND_FRONTEND.equals(pending.getKind())) {
                continue;
            }
            if (BooleanUtils.isTrue(pending.getReq())) {
                continue;
            }
            long atMs = System.currentTimeMillis();
            PendingToolCall marked;
            synchronized (submitLockFor(runId)) {
                PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
                if (fresh == null || !PendingToolCall.PENDING.equals(fresh.getStatus())) {
                    // 已决/已消失：交给 await 的 L0 分支直接消费既有决策，这里不补发
                    continue;
                }
                marked = this.store.markRequestEmitted(runId, pending.getToolCallId(), atMs);
            }
            pending.setReq(Boolean.TRUE);
            pending.setReqAtMs(marked == null || marked.getReqAtMs() == 0L ? atMs : marked.getReqAtMs());
            if (confirm) {
                out.confirmRequest(pending);
            } else {
                out.frontendToolRequest(pending, suspendWaitSeconds(pending));
            }
        }
    }

    /**
     * 确认门：阻塞等人工决策，返回 Redis 里的<b>最终条目</b>（调用方据此决定执行与否）。
     *
     * <p><b>无上限</b>：一直等到批准 / 拒绝 / 取消。
     */
    public PendingToolCall awaitDecision(String runId, PendingToolCall pending) {
        return await(runId, pending, true);
    }

    /**
     * 前端工具：阻塞等前端回灌结果。上限见 {@link #suspendWaitSeconds(PendingToolCall)} ——
     * 即时执行类前端工具 120s（等机器回执的兜底）；{@code generative_form} 无上限（等的是人填表）。
     */
    public PendingToolCall awaitFrontendResult(String runId, PendingToolCall pending) {
        return await(runId, pending, false);
    }

    private PendingToolCall await(String runId, PendingToolCall pending, boolean confirm) {
        boolean prePublished = this.properties.getPark().isEnabled() && BooleanUtils.isTrue(pending.getReq());
        PendingToolCall decided = decidedRequestSlot(runId, pending);
        if (decided != null) {
            return decided;
        }
        AwaitPreparation preparation = prepareAwait(runId, pending, confirm, prePublished);
        if (preparation.decided() != null) {
            return preparation.decided();
        }
        AwaitState state;
        try {
            preparation.out().completeSubscriptions();
            long startedAt = System.currentTimeMillis();
            String sessionId = snapshotSessionId(runId);
            state = new AwaitState(runId, pending, confirm, preparation, startedAt, sessionId);
        } catch (RuntimeException ex) {
            abortAwait(runId, pending, preparation);
            throw ex;
        }
        if (this.properties.getPark().isEnabled()) {
            return parkAwait(state);
        }
        return waitForDecision(state);
    }

    private AwaitPreparation prepareAwait(String runId, PendingToolCall pending, boolean confirm,
                                          boolean prePublished) {
        Integer timeoutSeconds = this.suspendWaitSeconds(pending);
        LeaseService leases = leases();
        LeaseService.Lease lease = null;
        boolean leaseCreated = false;
        if (leases != null) {
            LeaseService.AcquireResult acquired = leases.acquireFenced(this.store.runLeaseKey(runId), this.store.fenceKey(runId),
                    this.properties.getLease().getTtl(), null);
            if (acquired.outcome() == LeaseService.AcquireOutcome.UNAVAILABLE
                    || acquired.outcome() == LeaseService.AcquireOutcome.ACQUIRED && acquired.lease() == null) {
                throw new AiStateUnavailableException("Cannot confirm resume lease before await runId=" + runId);
            }
            lease = acquired.lease();
            leaseCreated = acquired.created();
        }
        Latch latch = null;
        AutoCloseable cancelHandle = null;
        try {
            PendingToolCall decided = reserveRequestSlot(runId, pending);
            if (decided != null) {
                AwaitPreparation preparation = new AwaitPreparation(timeoutSeconds, lease, leaseCreated, null, null, null,
                        decided);
                abortAwait(runId, pending, preparation);
                return preparation;
            }
            String key = key(runId, pending.getToolCallId());
            Latch awaitLatch = this.latches.computeIfAbsent(key, ignored -> new Latch());
            latch = awaitLatch;
            cancelHandle = this.cancellations.onCancel(runId, awaitLatch::signal);
            SseChatEmitter out = this.registry.of(runId);
            if (!prePublished) {
                if (confirm) {
                    out.confirmRequest(pending);
                } else {
                    out.frontendToolRequest(pending, timeoutSeconds);
                }
            }
            return new AwaitPreparation(timeoutSeconds, lease, leaseCreated, latch, cancelHandle, out, null);
        } catch (RuntimeException ex) {
            abortAwait(runId, pending, lease, leaseCreated, latch, cancelHandle);
            throw ex;
        }
    }

    private PendingToolCall decidedRequestSlot(String runId, PendingToolCall pending) {
        synchronized (submitLockFor(runId)) {
            PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
            return fresh != null && fresh.isResolved() ? consumeDecided(runId, pending.getToolCallId(), fresh) : null;
        }
    }

    private void abortAwait(String runId, PendingToolCall pending, AwaitPreparation preparation) {
        abortAwait(runId, pending, preparation.lease(), preparation.leaseCreated(), preparation.latch(),
                preparation.cancelHandle());
    }

    private void abortAwait(String runId, PendingToolCall pending, LeaseService.Lease lease, boolean leaseCreated,
                            Latch latch, AutoCloseable cancelHandle) {
        if (latch != null) {
            String key = key(runId, pending.getToolCallId());
            this.latches.remove(key, latch);
            this.armedKeys.remove(key);
        }
        if (cancelHandle != null) {
            closeCancelHandle(cancelHandle, runId);
        }
        if (leaseCreated && lease != null) {
            releaseWaitingLease(lease, runId);
        }
    }

    private PendingToolCall parkAwait(AwaitState state) {
        if (this.cancellations.cancelState(state.runId) == CancellationRegistry.CancelState.CANCELLED) {
            PendingToolCall cancelled = cancel(state.runId, state.pending, state.confirm, state.startedAt);
            handOffCancelFinalizationIfUnwritable(state.runId);
            return cancelled;
        }
        PendingToolCall settled = switchParkedLifecycle(state.runId, state.pending, state.lease);
        if (settled != null) {
            closeCancelHandle(state.cancelHandle, state.runId);
            handOffLease(state.lease, state.runId);
            return settled;
        }
        closeCancelHandle(state.cancelHandle, state.runId);
        AiTrace.eventOn(state.runId, state.sessionId, "approval_park", "toolCallId", state.pending.getToolCallId(),
                "tool", state.pending.getName(), "kind", state.confirm ? "confirm" : "frontend");
        log.info("park: waiting for human runId={} toolCallId={} tool={} kind={} (request frame delivered and stream closed; thread returned, resume rebuilds execution after the decision)", state.runId, state.pending.getToolCallId(), state.pending.getName(),
                state.confirm ? "confirm" : "frontend");
        scheduleParkedExpiries(state);
        throw new RunParkedException(state.runId, state.pending.getToolCallId(), state.pending.getKind());
    }

    private void scheduleParkedExpiries(AwaitState state) {
        boolean scheduled = false;
        for (PendingToolCall parked : this.store.pendingsLenient(state.runId)) {
            if (!PendingToolCall.PENDING.equals(parked.getStatus())
                    || !PendingToolCall.KIND_FRONTEND.equals(parked.getKind())) {
                continue;
            }
            Integer parkedTimeout = suspendWaitSeconds(parked);
            if (parkedTimeout != null) {
                scheduleParkedFrontendExpiry(state.runId, parked, parkedTimeout);
                scheduled = true;
            }
        }
        if (!scheduled && !state.confirm && state.timeoutSeconds != null) {
            scheduleParkedFrontendExpiry(state.runId, state.pending, state.timeoutSeconds);
        }
    }

    private PendingToolCall waitForDecision(AwaitState state) {
        this.beacon.beginGateWait(state.runId);
        if (state.sessionId != null) {
            AiTrace.bind(state.runId, state.sessionId);
        }
        AiTrace.eventOn(state.runId, state.sessionId, "approval_suspend", "toolCallId", state.pending.getToolCallId(),
                "tool", state.pending.getName(), "kind", state.confirm ? "confirm" : "frontend",
                "timeoutS", state.timeoutSeconds == null ? "none" : state.timeoutSeconds,
                "preflight", state.pending.getPreflight() != null);
        try {
            return waitLoop(state);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("park wait interrupted (entry stays pending; no timeout outcome written) runId={} toolCallId={}",
                    state.runId, state.pending.getToolCallId(), ex);
            PendingToolCall fresh = this.store.pendingLenient(state.runId, state.pending.getToolCallId());
            return ObjectUtils.getIfNull(fresh, state.pending);
        } finally {
            finishAwait(state);
        }
    }

    private PendingToolCall waitLoop(AwaitState state) throws InterruptedException {
        while (true) {
            WaitStep step = pollDecision(state);
            if (step.finished()) {
                return step.result();
            }
            if (step.retry()) {
                continue;
            }
            if (!state.latch.isSignaledAfterAwait(step.sliceMs())) {
                heartbeatAwait(state);
            }
        }
    }

    private WaitStep pollDecision(AwaitState state) throws InterruptedException {
        CancellationRegistry.CancelState cancelState = this.cancellations.cancelState(state.runId);
        if (cancelState == CancellationRegistry.CancelState.CANCELLED) {
            return WaitStep.finished(cancel(state.runId, state.pending, state.confirm, state.startedAt));
        }
        if (cancelState == CancellationRegistry.CancelState.UNKNOWN) {
            if (!state.cancelUnknownWarned) {
                log.warn("confirm gate cancel state unknown (Redis read failed; keep waiting, do not finish as cancelled) runId={}", state.runId);
                state.cancelUnknownWarned = true;
            }
        } else {
            state.cancelUnknownWarned = false;
        }
        PendingToolCall fresh;
        synchronized (submitLockFor(state.runId)) {
            fresh = this.store.pendingLenient(state.runId, state.pending.getToolCallId());
        }
        if (fresh != null && fresh.isResolved()) {
            state.handedOff = true;
            handOffLease(state.lease, state.runId);
            return WaitStep.finished(fresh);
        }
        return expiryStep(state);
    }

    private WaitStep expiryStep(AwaitState state) throws InterruptedException {
        long sliceMs = HEARTBEAT_SECONDS * 1000L;
        if (state.timeoutSeconds == null) {
            return WaitStep.ongoing(sliceMs);
        }
        long remain = state.startedAt + state.timeoutSeconds * 1000L - System.currentTimeMillis();
        if (remain > 0) {
            return WaitStep.ongoing(Math.min(sliceMs, remain));
        }
        state.handedOff = true;
        handOffLease(state.lease, state.runId);
        try {
            return WaitStep.finished(expireFrontend(state.runId, state.pending, state.timeoutSeconds));
        } catch (RuntimeException ex) {
            log.warn("decision guard unavailable for frontend receipt expiry (stays PENDING, retry next tick; nothing persisted, no frame sent) runId={} toolCallId={}", state.runId,
                    state.pending.getToolCallId(), ex);
            state.latch.isSignaledAfterAwait(HEARTBEAT_SECONDS * 1000L);
            return WaitStep.retryLater();
        }
    }

    private void heartbeatAwait(AwaitState state) {
        state.heartbeatTicks++;
        this.beacon.pulse(state.runId);
        if (state.lease != null && state.heartbeatTicks % state.renewEveryTicks == 0L) {
            renewWaitingLease(state.lease, state.runId);
        }
        state.out.heartbeat(heartbeatData(state.runId, state.pending, state.confirm, state.timeoutSeconds,
                (System.currentTimeMillis() - state.startedAt) / 1000));
    }

    private void finishAwait(AwaitState state) {
        this.beacon.endGateWait(state.runId);
        String key = key(state.runId, state.pending.getToolCallId());
        this.latches.remove(key, state.latch);
        this.armedKeys.remove(key);
        if (state.lease != null && !state.handedOff) {
            releaseWaitingLease(state.lease, state.runId);
        }
        closeCancelHandle(state.cancelHandle, state.runId);
    }

    private record AwaitPreparation(Integer timeoutSeconds, LeaseService.Lease lease, boolean leaseCreated, Latch latch,
                                    AutoCloseable cancelHandle, SseChatEmitter out, PendingToolCall decided) {
    }

    private record WaitStep(boolean finished, PendingToolCall result, boolean retry, long sliceMs) {

        private static WaitStep finished(PendingToolCall result) {
            return new WaitStep(true, result, false, 0L);
        }

        private static WaitStep ongoing(long sliceMs) {
            return new WaitStep(false, null, false, sliceMs);
        }

        private static WaitStep retryLater() {
            return new WaitStep(false, null, true, 0L);
        }

    }

    private final class AwaitState {

        private final String runId;
        private final PendingToolCall pending;
        private final boolean confirm;
        private final Integer timeoutSeconds;
        private final LeaseService.Lease lease;
        private final Latch latch;
        private final AutoCloseable cancelHandle;
        private final SseChatEmitter out;
        private final int renewEveryTicks;
        private final long startedAt;
        private final String sessionId;
        private long heartbeatTicks;
        private boolean handedOff;
        private boolean cancelUnknownWarned;

        private AwaitState(String runId, PendingToolCall pending, boolean confirm, AwaitPreparation preparation,
                           long startedAt, String sessionId) {
            this.runId = runId;
            this.pending = pending;
            this.confirm = confirm;
            this.timeoutSeconds = preparation.timeoutSeconds();
            this.lease = preparation.lease();
            this.latch = preparation.latch();
            this.cancelHandle = preparation.cancelHandle();
            this.out = preparation.out();
            this.renewEveryTicks = leaseRenewEveryTicks();
            this.startedAt = startedAt;
            this.sessionId = sessionId;
        }

    }

    /**
     * 注销取消监听者（幂等；失败只留痕，不影响正在收尾的这一轮）。
     */
    private static void closeCancelHandle(AutoCloseable cancelHandle, String runId) {
        try {
            cancelHandle.close();
        } catch (Exception ex) {
            log.warn(
                    "could not deregister cancel listener runId={}", runId, ex);
        }
    }

    /**
     * <b>park 退出的原子生命周期切换</b>：与 {@code submitDecision}/{@code submitFrontendResult} 的
     * "落库 → 回执帧 → 唤醒"共用<b>同一把 run 条带锁</b>（{@link #submitLockFor(String)}）。
     *
     * <p>为什么必须原子：把"还租"留在锁外会形成"闸门已预登记、但没人 {@code await}"的窗口。
     * 决策落在窗口内时 {@code signal} 返回 true（唤醒的是预登记闸门），决策侧据此不再派发续跑；
     * 随后 park 线程摘闸门退出 ⇒ 一轮没有任何驱动方。
     *
     * <p>两个出口：
     * <ul>
     * <li>锁内复读<b>已决</b> ⇒ 返回该条目：调用方按"决策到达"口径交棒并继续驱动 ——
     *     恰一个驱动方，决策侧 {@code woke=true} 的跳过因此是正确的；</li>
     * <li>锁内复读<b>未决</b> ⇒ 先归还这一任（按 {@code key + owner + epoch} 取回<b>创建者句柄</b>）、
     *     再摘本 run 全部闸门，返回 {@code null}，调用方 park。
     *     顺序不可交换：先摘闸门再还租，决策方会以同 owner 重入抢到本线程手里的租约并派发，
     *     随后本线程的还租又把这任租约删掉（fencing 被削弱）。两步同在锁内，决策要么看到
     *     "闸门还在"（signal 命中 ⇒ 本线程接手），要么看到"闸门已摘"（signal 必 miss ⇒
     *     死卡兜底派发）；不存在"命中却无人接力"的第三种。</li>
     * </ul>
     */
    private PendingToolCall switchParkedLifecycle(String runId, PendingToolCall pending, LeaseService.Lease lease) {
        synchronized (submitLockFor(runId)) {
            // C2：非抛读口 —— 读失败不得把"还租 + 摘闸门 + park"整条路变成异常出口。
            PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
            if (fresh != null && fresh.isResolved()) {
                return fresh;
            }
            releaseCreatorLease(lease, runId);
            clearWaiterLatches(runId);
            return null;
        }
    }

    /**
     * 未决 park 出口的还租：按<b>谁创建谁释放</b>归还这一任的<b>原始创建者句柄</b>。
     *
     * <p>等待方若以同 owner 重入复用了别的驱动方创建的那一任，手里这份句柄 {@code created=false}
     * （没有释放权），直接还它不会删 Redis 里的租约；创建者随后收尾时再还，就可能在决策侧
     * 复用同一 epoch 派发之后把它删掉（续跑校验 {@code LOST}、run 停在 SUSPENDED）。
     * 因此按 {@code key + owner + epoch} 从进程内视图取回创建者句柄并归还。
     *
     * <p>创建者句柄缺失（已释放/已过期）⇒ 按等待方句柄自己的创建权收尾：
     * {@code created=false} 幂等无操作；{@code created=true} 必须直接尝试归还，
     * 失败/结果未知即<b>失败关闭</b> —— 不得伪造创建权，也不得带着"谁在驱动"不明的租约进入 park。
     * 句柄在但归还失败/结果未知同样失败关闭。
     */
    private void releaseCreatorLease(LeaseService.Lease lease, String runId) {
        LeaseService leases = leases();
        if (leases == null || lease == null) {
            return;
        }
        LeaseService.Lease creator = leases.heldLease(lease.key(), lease.owner())
                .filter(held -> held.epoch() == lease.epoch())
                .orElse(null);
        if (creator == null) {
            if (!lease.created()) {
                releaseWaitingLease(lease, runId);
                return;
            }
            if (!leases.isReleased(lease)) {
                throw new AiStateUnavailableException("Cannot release the resume lease created for the parked run runId="
                        + runId + " epoch=" + lease.epoch());
            }
            return;
        }
        if (!leases.isReleased(creator)) {
            throw new AiStateUnavailableException("Cannot release the resume lease created for the parked run runId="
                    + runId + " epoch=" + creator.epoch());
        }
    }

    /**
     * 摘掉本 run 的<b>全部</b>等待闸门（先摘闸门、后摘预登记标记，与 {@link #disarm} / {@code await.finally}
     * 同序）。只摘单张卡不够：同批其余卡也不会再被 {@code await}，留下的闸门会让
     * {@link #hasActiveLatch} 恒真，挡住死卡兜底。
     */
    private void clearWaiterLatches(String runId) {
        String prefix = latchPrefix(runId);
        for (String key : this.latches.keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            Latch latch = this.latches.get(key);
            if (latch != null) {
                this.latches.remove(key, latch);
            }
            this.armedKeys.remove(key);
        }
    }

    /**
     * 把续跑权<b>交棒</b>给驱动方（决策到达 / 前端超时两个出口同形）：不释放，续租转给调度器。
     *
     * <p>为什么含续租：等待方退出等待之后，继续驱动这一轮的是外层循环（已放行的工具要执行、
     * 后续帧要产出），"持有 + 续租"必须跟着驱动方走；终态由 {@code RunStore.save} 释放
     * （那里同时停掉续租任务）。
     *
     * <p><b>存活判据</b>：续租任务每一拍先问"这一轮还需要我活着吗" —— 快照存在且<b>非终态</b>，
     * 且本进程仍是这一任租约的主人（{@code heldRunEpoch == lease.epoch}）。判据转假 ⇒ 停续租 + 释放，
     * 于是"驱动线程悄悄死掉、快照停在 RUNNING"不会留下一个永远续租的僵尸租约。
     *
     * <p><b>身份一律按记录显式携带</b>（{@code runId} 由调用方给出，租约键形不认得时也一样）：
     * 两参 {@code markDriving(lease)} 取的是"登记这一拍的线程身份"，而交棒线程未必带身份
     * （恢复型入口 / 池化线程），续租回调就会在空身份下读身份定键的数据。
     */
    private void handOffLease(LeaseService.Lease lease, String runId) {
        if (lease == null) {
            return;
        }
        String leaseRunId = runIdOf(lease);
        if (leaseRunId == null) {
            // 键形不认得（非本类拼的键）：没有可靠的存活判据（判据恒真），但身份仍按记录显式带进来
            LeaseService holder = leases();
            if (holder != null) {
                holder.markDriving(lease, null, recordIdentityNow(runId));
            }
            return;
        }
        markDrivingGuarded(lease, leaseRunId);
    }

    /**
     * 交续租调度器，<b>带存活判据</b>（R2：决策到达 / 前端超时 / 死卡兜底派发三条路径共用）。
     *
     * <p>判据 = {@link #stillDriving}（快照非终态 ∧ 本进程仍是该 epoch 主人）：判据转假 ⇒
     * 停续租 + 归还租约。没有这一层的"恒真续租"会在驱动任务死掉时把租约永久攥住。
     */
    private void markDrivingGuarded(LeaseService.Lease lease, String runId) {
        LeaseService holder = leases();
        if (holder == null || lease == null || runId == null) {
            return;
        }
        // 判据在<b>续租线程</b>上执行：身份随租约携带（记录身份），不是"那一拍线程碰巧是谁"。
        TenantUser identity = recordIdentityNow(runId);
        holder.markDriving(lease, () -> isStillDriving(runId, lease, identity), identity);
    }

    /**
     * 排队期续租：in-flight 标记覆盖“已入池但 runResume 尚未收尾”；ACCEPTED 后不能只靠该标记，
     * 否则任务 finally 清 false 会误停已交棒的驱动续租，故用 OR 组合既有交棒判据。
     */
    private void markDrivingForDispatch(LeaseService.Lease lease, String runId, AtomicBoolean dispatchInFlight) {
        LeaseService holder = leases();
        if (holder == null || lease == null || runId == null) {
            return;
        }
        TenantUser identity = recordIdentityNow(runId);
        holder.markDriving(lease, () -> dispatchInFlight.get() || hasActiveLatch(runId)
                || isStillDriving(runId, lease, identity), identity);
    }

    /**
     * 交棒后的存活判据：快照仍非终态，且本进程仍是该租约的主人。
     *
     * <p><b>轻量状态口</b>：回答"是否终态"若走 {@link RunStore#get}，要反序列化整份快照
     * （含整窗 {@code messageJson}），而这个判据在<b>续租线程</b>上每 {@code lease.renew-interval}
     * （默认 10s）跑一拍。这里改调 {@link RunStore#isSnapshotNotTerminal(String, TenantUser)}：
     * 只读轻量状态键（{@code ai:runstate:}，缺失才回退快照原文的顶层 {@code status}），口径不变 ——
     * <b>不存在/终态</b> ⇒ false；<b>读失败</b> ⇒ true（保守）。
     *
     * <p><b>身份</b>：本判据跑在续租线程上，那里没有请求身份；状态键与租约键都由身份拼出。
     * 用显式记录身份的重载，否则带身份的轮次第一拍就判"驱动者已不在" ⇒ 提前还租 ⇒ 另一实例可接管
     * （双驱动）。
     *
     * <p>读失败（Redis 抖动）按"仍活着"处理：判据误判为假会提前放掉一个正在跑的轮的续跑权，
     * 代价远大于多续一拍（续租本身会失败并走 {@code renewTick} 的既有降级）。
     */
    private boolean isStillDriving(String runId, LeaseService.Lease lease, TenantUser identity) {
        try {
            if (!this.store.isSnapshotNotTerminal(runId, identity)) {
                return false;
            }
            if (this.store.heldRunEpoch(runId) != lease.epoch()) {
                return false;
            }
            ResumeService service = this.resumeServiceProvider == null ? null : this.resumeServiceProvider.getIfAvailable();
            return service == null || service.isResuming(runId) || hasActiveLatch(runId);
        } catch (Exception ex) {
            log.warn("Failed to read driving authority state runId={}; treating as still driving", runId, ex);
            return true;
        }
    }

    /**
     * 租约键 → runId（键形 {@code ai:lease:run:{<tenantId>:<userId>}:run:<runId>}；不匹配返回 null = 判据退化为恒真）。
     *
     * <p>反解一律交给 {@link RunStore#runIdFromLeaseKey(String)} —— 键形知识只留在 RunStore 一处。
     * 这里若自己 {@code substring(前缀长度)}，在租约键带 {@code {<tenantId>:<userId>}} tag、runId 位于 tag 外之后，
     * 那个写法会把 runId 反解成 tag ⇒ 存活判据读不到快照 ⇒ 每拍"判据转假"并释放
     * 租约（续跑权静默丢失）。键形一变就要跟着改的反解点，只应存在于拼键的那个类里。
     */
    private static String runIdOf(LeaseService.Lease lease) {
        return lease == null ? null : RunStore.runIdFromLeaseKey(lease.key());
    }

    /**
     * 等待期续租的节拍（心跳跳数）= {@code lease.renew-interval} / {@link #HEARTBEAT_SECONDS}，下限 1 跳。
     */
    private int leaseRenewEveryTicks() {
        Duration interval = this.properties.getLease().getRenewInterval();
        long millis = ObjectUtils.getIfNull(interval, Duration.ZERO).toMillis();
        return (int) Math.max(1L, Math.round(millis / (HEARTBEAT_SECONDS * 1000.0)));
    }

    /**
     * 等待期续租：失败只留痕（租约已被接管时，人等人的路径不受影响；fencing 写会拒掉陈旧写）。
     */
    private void renewWaitingLease(LeaseService.Lease lease, String runId) {
        LeaseService leases = leases();
        if (leases == null) {
            return;
        }
        if (!leases.isRenewed(lease, this.properties.getLease().getTtl())) {
            log.warn("lease renewal failed while waiting (another instance may have taken over: the decision still converges, but this process no longer owns resume) runId={} epoch={}", runId, lease.epoch());
        }
    }

    /**
     * 等待方离开且<b>没有</b>交棒时的释放（epoch scoped：错 epoch 不删别人的租约）。
     */
    private void releaseWaitingLease(LeaseService.Lease lease, String runId) {
        LeaseService leases = leases();
        if (leases == null) {
            return;
        }
        if (!leases.isReleased(lease)) {
            if (log.isDebugEnabled()) {
                log.debug("waiter's resume lease release had no effect (current holder is no longer this epoch) runId={} epoch={}", runId, lease.epoch());
            }
        }
    }

    /**
     * L0：请求帧的"发车位"。
     *
     * <p>两件事在<b>同一把提交锁内</b>完成（与 {@link #submitDecision} / {@link #submitFrontendResult}
     * 的"落库 → 发回执帧 → 唤醒"共享同一互斥，因此"读到的已决"一定伴随已经写出去的回执帧）：
     * <ol>
     * <li><b>已决则不发</b>：条目状态已非 {@code PENDING} ⇒ 返回该条目，调用方直接消费既有决策
     *     （批准 → 执行；拒绝 → 未执行回填；前端结果 → 用既有 resultText），<b>不发请求帧、不断流</b>，
     *     避免前端把一张早已收敛的卡瞬时复活；</li>
     * <li><b>未决则置位</b>：{@link RunStore#markRequestEmitted} 在 Redis 条目上落 {@code req=true} + 时刻，
     *     随后 {@code await} 才发帧。刷新恢复据此只重建"真的发过请求帧"的卡。</li>
     * </ol>
     *
     * <p>预登记闸门（{@link #arm}）在已决分支一并归还：本方法不会进入等待，闸门留着会让
     * {@link #hasActiveLatch} 在整批结算前恒真，挡住本进程的死卡兜底。归还动作与 {@code await}
     * 的 {@code finally} 同序（先摘闸门、后摘预登记标记）。
     *
     * <p><b>置位后要再判一次。</b>{@link RunStore#markRequestEmitted} 是
     * 「读 → 判 → 写」而非原子 CAS：读时还是 {@code PENDING}、写前被另一实例决策，返回的就是一个
     * <b>已决</b>条目（{@code RunStore} 原样返回、不覆写）。此时若照常发帧，同一个洞会在更窄的
     * 跨进程窗口里复发 —— 故写后复判，已决则按已决消费（同样不发帧、不断流、归还闸门）。
     *
     * @return 已决条目（调用方直接消费）；未决返回 null（请求帧已获准发射、req 位已落）
     */
    private PendingToolCall reserveRequestSlot(String runId, PendingToolCall pending) {
        synchronized (submitLockFor(runId)) {
            // C2：guard 读失败不得让"请求帧发射"路径整体失败；非抛读口仍能拿到原始条目。
            PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
            if (fresh != null && fresh.isResolved()) {
                return consumeDecided(runId, pending.getToolCallId(), fresh);
            }
            long atMs = System.currentTimeMillis();
            PendingToolCall marked = this.store.markRequestEmitted(runId, pending.getToolCallId(), atMs);
            if (marked != null && marked.isResolved()) {
                // 读后写前被决（跨进程；单实例由本锁串行化，不可达）：置位作废，按已决消费
                return consumeDecided(runId, pending.getToolCallId(), marked);
            }
            // 内存副本同步：同一批里的日志/后续判断读到的是"已发帧"的条目，而不是 saveSuspended 那版
            pending.setReq(Boolean.TRUE);
            pending.setReqAtMs(marked == null || marked.getReqAtMs() == 0L ? atMs : marked.getReqAtMs());
            return null;
        }
    }

    /**
     * 已决分支的统一收尾：归还 {@link #arm} 预登记但不会进入等待的闸门（先摘闸门、后摘预登记标记，
     * 与 {@code disarm} / {@code await.finally} 同序），留日志后把条目交给调用方消费。
     */
    private PendingToolCall consumeDecided(String runId, String toolCallId, PendingToolCall decided) {
        String key = key(runId, toolCallId);
        Latch latch = this.latches.get(key);
        if (latch != null) {
            this.latches.remove(key, latch);
        }
        this.armedKeys.remove(key);
        log.info("entry already decided; skipping request frame (consuming the existing decision) runId={} toolCallId={} status={}", runId, toolCallId,
                decided.getStatus());
        return decided;
    }

    /**
     * park 退出时的取消收尾交棒：<b>只有</b>本进程这一拍已无法写（租约不可确认 / 确定丢租 /
     * fence 越过本进程）才交棒。
     *
     * <p>判据复用唯一写门 {@link RunStore#isWritePermitted(String, String)}（与快照、帧、台账
     * 同一套）：写权限正常的 park 取消<b>不</b>交棒 —— 本线程随后的 {@code cancelTerminal} 会落
     * CANCELLED 并补终帧，再交棒就是第二条终帧。
     */
    private void handOffCancelFinalizationIfUnwritable(String runId) {
        if (this.cancelFinalizer == null) {
            return;
        }
        boolean writable;
        try {
            writable = this.store.isWritePermitted(runId, "cancel handoff");
        } catch (RuntimeException ex) {
            log.warn("write permission check failed before park cancel handoff; treating as unwritable runId={}",
                    runId, ex);
            writable = false;
        }
        if (writable) {
            return;
        }
        try {
            boolean handed = this.cancelFinalizer.isHandedOff(runId, CancelledRunFinalizer.CAUSE_PARK_EXIT);
            log.warn("park cancel: no write access in this process, cancel closeout handed off (receiver re-acquires the lease and writes CANCELLED plus the final frame; this thread emits no more frames) runId={} handed={}", runId, handed);
        } catch (RuntimeException ex) {
            log.warn("park cancel hand-off failed (cancel fact remains in ai:cancel:{<tenantId>:<userId>}:run:<runId>) runId={}", runId, ex);
        }
    }

    /**
     * 取消落地：把仍 {@code PENDING} 的挂起条目标为
     * {@link PendingToolCall#CANCELLED}（未执行），发一帧与人工决策同形的结局帧，
     * 然后由 {@code SpToolCallingManager} 在事件边界终止整轮（终态 {@code done{cancelled:true}}）。
     */
    private PendingToolCall cancel(String runId, PendingToolCall pending, boolean confirm, long startedAt) {
        PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
        if (fresh == null) {
            fresh = pending;
        }
        if (PendingToolCall.PENDING.equals(fresh.getStatus())) {
            fresh.setStatus(PendingToolCall.CANCELLED);
            fresh.setOutcome(ToolOutcome.CANCELLED.wire());
            fresh.setCode(ToolOutcome.CODE_RUN_CANCELLED);
            fresh.setReason("RUN_CANCELLED");
            fresh.setExecuted(false);
            fresh.setResolvedAtMs(System.currentTimeMillis());
            fresh.setResultText("本轮对话已被用户取消，该工具未执行。");
            markDecisionRecoveryDue(runId);
            if (!this.store.isPendingCancelled(runId, fresh)) {
                PendingToolCall current = this.store.pendingLenient(runId, pending.getToolCallId());
                return ObjectUtils.getIfNull(current, pending);
            }
        }
        SseChatEmitter out = this.registry.of(runId);
        if (confirm) {
            out.confirmDecision(fresh, "cancel", fresh.getReason(), 0L);
        } else {
            out.frontendToolResult(fresh, fresh.getResultText());
        }
        afterDecisionReceipt(runId);
        log.info("park wait cancelled runId={} toolCallId={} kind={} waitedS={}", runId, pending.getToolCallId(),
                confirm ? "confirm" : "frontend-tool", (System.currentTimeMillis() - startedAt) / 1000);
        traceDecision(runId, pending.getToolCallId(), "cancel", fresh, "ACCEPTED", "user");
        return fresh;
    }

    /**
     * 前端工具回执兜底收口（<b>只对有时限的前端工具</b>，见 {@link #suspendWaitSeconds}）：
     * 把结局也写进外置状态（重启后仍可读）。
     *
     * <p>结局语义：等待的是前端的回执 ⇒ 超时只说明"回执没回来"，<b>结局未知</b>
     * （{@code FRONTEND_TIMEOUT}）—— 副作用可能已经发生（如文件已落盘），故不再写
     * "本次调用未获得数据"这种会被读成"什么都没发生"的措辞。
     *
     * <p><b>确认门没有这条路径</b>：确认卡只由人收摊，系统不再
     * 产生 {@code decision=timeout} 帧。
     */
    private PendingToolCall expireFrontend(String runId, PendingToolCall pending, int timeoutSeconds) {
        return expireFrontendClaimed(runId, pending, timeoutSeconds).entry();
    }

    /**
     * 前端回执超时的<b>单写者</b>版本：guard 与完整超时条目由同槽 Lua 原子写入，
     * 胜者才发结局帧。
     *
     * <p>为什么需要 guard：到期判定现在有<b>两个</b>入口 —— 原实例进程内的 park 定时器，与任一实例的
     * 运行期扫描/重挂（{@code convergeExpiredParkedFrontend}）。两边同时到点会各写一次 {@code TIMEOUT}、
     * 各发一条 {@code frontend_tool_result}。guard 与人工决策/回灌共用同一把，于是"同一张卡只有
     * 一个结论写者"在跨实例上也成立；败方按幂等返回（不落库、不再发帧）。
     *
     * <p>降级口径：{@code tryApplyDecision} 返回 {@code null}（轻装配/替身不提供 guard）时保持旧行为 ——
     * 单写路径本来就没有第二个并发方；<b>抛异常</b>（guard 设施不可用）则失败关闭、原样上抛：
     * 本方法不落库、不发帧，由调用方的 catch 记录后下一拍重试。
     */
    private ExpiryResult expireFrontendClaimed(String runId, PendingToolCall pending, int timeoutSeconds) {
        PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
        if (fresh == null) {
            fresh = pending;
        }
        if (!PendingToolCall.PENDING.equals(fresh.getStatus())) {
            return new ExpiryResult(fresh, false, ExpiryEmission.NOT_ATTEMPTED, ExpiryEmission.NOT_ATTEMPTED);
        }
        PendingToolCall timedOut = applyFrontendTimeout(fresh, timeoutSeconds);
        markDecisionRecoveryDue(runId);
        RunStore.DecisionClaim claim = this.store.tryApplyDecision(runId, timedOut);
        if (claim == null) {
            return writeFrontendTimeout(runId, timedOut, timeoutSeconds);
        }
        if (!claim.won()) {
            PendingToolCall current = this.store.pendingLenient(runId, pending.getToolCallId());
            PendingToolCall entry = ObjectUtils.getIfNull(current, pending);
            if (PendingToolCall.PENDING.equals(entry.getStatus()) && isStaleExpiryClaim(claim.recorded())) {
                PendingToolCall raw = rawOr(entry, runId, pending.getToolCallId());
                if (PendingToolCall.PENDING.equals(raw.getStatus())) {
                    PendingToolCall repaired = applyFrontendTimeout(raw, timeoutSeconds);
                    RunStore.DecisionClaim repair = this.store.tryRepairDecision(runId, repaired, claim.recorded());
                    if (repair != null && repair.won()) {
                        return new ExpiryResult(repaired, true, ExpiryEmission.NOT_ATTEMPTED,
                                ExpiryEmission.NOT_ATTEMPTED);
                    }
                }
            }
            return new ExpiryResult(entry, false, ExpiryEmission.NOT_ATTEMPTED, ExpiryEmission.NOT_ATTEMPTED);
        }
        return completeFrontendTimeoutDecision(runId, timedOut);
    }

    /**
     * 到期 guard 是否已经"超龄到可以判定持有者已死"（{@code <status>|<atMs>|<instanceId>}）。
     *
     * <p>阈值刻意远大于一次正常落库（毫秒级），只用来修补"抢到 guard 后进程崩溃"这一种现场；
     * 正常双写竞争里败方看到的 guard 恒是新鲜的 ⇒ 不会补写、不会造第二条帧。
     */
    private static boolean isStaleExpiryClaim(String recorded) {
        if (recorded == null) {
            return false;
        }
        String[] parts = recorded.split(java.util.regex.Pattern.quote("|"), -1);
        if (parts.length < 2 || !PendingToolCall.TIMEOUT.equals(parts[0])) {
            return false;
        }
        try {
            long atMs = Long.parseLong(parts[1]);
            return atMs > 0L && System.currentTimeMillis() - atMs > EXPIRY_CLAIM_STALE_MS;
        } catch (NumberFormatException ex) {
            log.warn("Ignoring malformed expiry claim timestamp", ex);
            return false;
        }
    }

    /**
     * guard 抢到后必须看<b>原始</b>条目（{@code pendingLenient} 已把刚写的 guard 合进视图）。
     */
    private PendingToolCall rawOr(PendingToolCall fallback, String runId, String toolCallId) {
        try {
            PendingToolCall raw = this.store.pendingRaw(runId, toolCallId);
            return ObjectUtils.getIfNull(raw, fallback);
        } catch (RuntimeException ex) {
            log.warn(
                    "could not read raw pending entry; using the copy already read runId={} toolCallId={}", runId,
                    toolCallId, ex);
            return fallback;
        }
    }

    /**
     * 落库 + 结局帧（调用方必须已经确定"本写者是这张卡的结论持有者"）。
     */
    private ExpiryResult writeFrontendTimeout(String runId, PendingToolCall fresh, int timeoutSeconds) {
        PendingToolCall timedOut = applyFrontendTimeout(fresh, timeoutSeconds);
        this.store.putPending(runId, timedOut);
        return completeFrontendTimeoutDecision(runId, timedOut);
    }

    private ExpiryResult completeFrontendTimeoutDecision(String runId, PendingToolCall timedOut) {
        ExpiryEmission frame = emitFrontendTimeoutFrame(runId, timedOut);
        ExpiryEmission trace = traceFrontendTimeoutDecision(runId, timedOut);
        afterDecisionReceipt(runId);
        return new ExpiryResult(timedOut, true, frame, trace);
    }

    private ExpiryEmission emitFrontendTimeoutFrame(String runId, PendingToolCall timedOut) {
        try {
            this.registry.of(runId).frontendToolResult(timedOut, timedOut.getResultText());
            return ExpiryEmission.EMITTED;
        } catch (RuntimeException ex) {
            log.error("frontend timeout result frame emission was not confirmed runId={} toolCallId={} (decision is already TIMEOUT; the frame will not be re-sent and resume compensation continues)",
                    runId, timedOut.getToolCallId(), ex);
            return ExpiryEmission.UNCONFIRMED;
        }
    }

    private ExpiryEmission traceFrontendTimeoutDecision(String runId, PendingToolCall timedOut) {
        try {
            traceDecision(runId, timedOut.getToolCallId(), "timeout", timedOut, "ACCEPTED", "system");
            return ExpiryEmission.EMITTED;
        } catch (RuntimeException ex) {
            log.warn("frontend timeout decision trace emission was not confirmed runId={} toolCallId={} (decision is already TIMEOUT; trace will not be repeated and resume compensation continues)",
                    runId, timedOut.getToolCallId(), ex);
            return ExpiryEmission.UNCONFIRMED;
        }
    }

    /**
     * 只设置结局字段（不落库/不发帧）：WAL 修补复用同一份文案与字段口径。
     */
    private static PendingToolCall applyFrontendTimeout(PendingToolCall fresh, int timeoutSeconds) {
        fresh.setStatus(PendingToolCall.TIMEOUT);
        fresh.setOutcome(ToolOutcome.TIMEOUT.wire());
        fresh.setCode(ToolOutcome.CODE_FRONTEND_TIMEOUT);
        fresh.setReason("FRONTEND_TIMEOUT");
        fresh.setExecuted(false);
        fresh.setResolvedAtMs(System.currentTimeMillis());
        fresh.setResultText(
                "前端工具 " + fresh.getName() + " 未在 " + timeoutSeconds + " 秒内收到前端回执，本次调用结局未知（不表示未发生）。");
        return fresh;
    }

    /**
     * 一次到期收敛的结论。帧与 trace 只在正常返回时记 {@code EMITTED}；异常后是否部分发出不可知，
     * 因而记 {@code UNCONFIRMED}，不得伪装成未发送或成功。
     */
    private record ExpiryResult(PendingToolCall entry, boolean winner, ExpiryEmission frameState,
                                ExpiryEmission traceState) {
    }

    private enum ExpiryEmission {

        EMITTED,

        NOT_ATTEMPTED,

        UNCONFIRMED

    }

    /**
     * 到期 guard 可判定"持有者已死"的阈值：远大于一次正常落库，避免正常竞争里误修补。
     */
    private static final long EXPIRY_CLAIM_STALE_MS = 30_000L;

    /**
     * <b>park 之后按 {@code expiresAt} 调度前端回执到期收敛</b>。
     *
     * <p>park 把等待线程交还了，到期判定不能随之消失：即时类前端工具（有
     * {@code app.ai.hitl.frontend-tool-timeout} 上限）到点仍 {@code PENDING} ⇒ 走
     * {@link #expireFrontend}（{@code TIMEOUT} + 结局帧 + 落库），并<b>派发一次续跑</b>。
     * 未收敛的决策失败按既有 park 重试预算与指数退避做有界重试，每拍重读条目；
     * 已被其它写者收敛的条目直接结束。winner 后的观测与 trace 各执行一次且独立容错，
     * 续跑补偿只重试派发，不重做决策、不重复结局帧。
     *
     * <p>为什么必须派发：到期是<b>系统裁决</b>（不是"无人时替用户继续"）—— 条目已收敛，这一轮如果
     * 既不驱动也不终帧，用户只会看到一张超时卡、永远等不到回答（E2E S-09 的契约是"卡收敛为终态、
     * 轮次继续到 done"）。派发与决策/回灌同一条有界通路（租约、池饱和重试、跨实例恢复都不变），
     * park 仍成立：不驻留线程，恢复依据全在 Redis。
     */
    private void scheduleParkedFrontendExpiry(String runId, PendingToolCall pending, int timeoutSeconds) {
        if (!isConversationVersionCurrent(runId)) {
            return;
        }
        long atMs = pending.getAtMs() == null || pending.getAtMs() <= 0 ? System.currentTimeMillis() : pending.getAtMs();
        Long expiresAt = pending.getExpiresAt();
        long deadlineMs = expiresAt == null || expiresAt <= 0 ? atMs + timeoutSeconds * 1000L : expiresAt;
        String toolCallId = pending.getToolCallId();
        String toolName = pending.getName();
        TenantUser identity = recordIdentityNow(runId);
        if (this.recoveryWorkQueue == null || identity == null) {
            log.warn("frontend receipt expiry after park unsupported in light assembly: shared recovery work queue/identity unavailable (no retry scheduled) runId={} toolCallId={}",
                    runId, toolCallId);
            return;
        }
        RecoveryChain chain = RecoveryChain.parkExpiry(toolCallId, toolName, timeoutSeconds,
                Math.max(1L, deadlineMs), 0, 0);
        RecoveryOfferResult result = this.recoveryWorkQueue.offerIfAbsent(identity, runId, chain);
        if (!result.isAccepted()) {
            log.warn("frontend receipt expiry after park offer rejected runId={} toolCallId={} status={} detail={}",
                    runId, toolCallId, result.status(), result.detail());
        }
    }

    private void handleParkWork(RecoveryWorkContext context) {
        RecoveryChain chain = context.chain();
        RecoveryChain.ParkExpiryState state = chain.park();
        if (state == null) {
            context.complete();
            return;
        }
        TenantUser identity = context.identity();
        try (RunContextScope.Scope ignored = RunContextScope.open(identity)) {
            if (!context.isClaimVerified()) {
                log.info("park expiry work skipped before side effect: claim/chain/generation/revision stale runId={} toolCallId={}",
                        context.runId(), state.toolCallId());
                context.complete();
                return;
            }
            ExpiryResult result;
            try {
                result = claimParkedFrontendExpiry(context.runId(), state.toolCallId(), state.toolName(),
                        state.timeoutSeconds(), identity);
            } catch (RuntimeException ex) {
                handleParkRetry(context, chain, state, ex);
                return;
            }
            if (result != null) {
                if (!canSettleParkDispatch(context, chain, state, "decision")) {
                    return;
                }
                completeParkedFrontendExpiry(context.runId(), state.toolCallId(), state.toolName(),
                        state.timeoutSeconds(), identity, result);
            } else if (isParkEntryTimedOut(context.runId(), state.toolCallId())) {
                if (!canSettleParkDispatch(context, chain, state, "compensation")) {
                    return;
                }
                if (this.recoveryWorkQueue.hasChain(context.identity(), context.runId(),
                        RecoveryChain.CONFIRM_CHAIN_KEY)) {
                    log.info("park expiry resume compensation skipped: confirm chain already queued runId={} toolCallId={}",
                            context.runId(), state.toolCallId());
                } else {
                    log.info("park expiry decision already applied; retrying resume compensation runId={} toolCallId={}",
                            context.runId(), state.toolCallId());
                    isParkedFrontendResumeDispatched(context.runId(), state.toolCallId(), identity);
                }
            }
            context.complete();
        }
    }

    private boolean canSettleParkDispatch(RecoveryWorkContext context, RecoveryChain chain,
                                          RecoveryChain.ParkExpiryState state, String stage) {
        boolean allowed;
        try {
            allowed = isParkDispatchAllowed(context);
        } catch (RuntimeException ex) {
            log.warn("park expiry {} dispatch check failed; scheduling bounded retry runId={} toolCallId={}",
                    stage, context.runId(), state.toolCallId(), ex);
            handleParkRetry(context, chain, state, ex);
            return false;
        }
        if (!allowed) {
            log.info("park expiry resume dispatch skipped: run terminal/deleted or expiry claim/generation/revision stale stage={} runId={} toolCallId={}",
                    stage, context.runId(), state.toolCallId());
            context.complete();
            return false;
        }
        return true;
    }

    private boolean isParkEntryTimedOut(String runId, String toolCallId) {
        try {
            PendingToolCall pending = this.store.pendingLenient(runId, toolCallId);
            return pending != null && PendingToolCall.TIMEOUT.equals(pending.getStatus());
        } catch (RuntimeException ex) {
            log.warn("park expiry compensation pending check failed (state unavailable) runId={} toolCallId={}",
                    runId, toolCallId, ex);
            throw new AiStateUnavailableException(
                    "Park expiry compensation pending check unavailable runId=" + runId, ex);
        }
    }

    private boolean isParkDispatchAllowed(RecoveryWorkContext context) {
        if (!context.isClaimVerified()) {
            return false;
        }
        try {
            RunSnapshot snapshot = this.store.get(context.runId());
            return snapshot != null && !RunSnapshot.isTerminal(snapshot.getStatus());
        } catch (RuntimeException ex) {
            log.warn("park expiry resume snapshot check failed (state unavailable) runId={} toolCallId={}",
                    context.runId(), context.chain().park() == null ? null : context.chain().park().toolCallId(), ex);
            throw new AiStateUnavailableException(
                    "Park expiry resume snapshot check unavailable runId=" + context.runId(), ex);
        }
    }

    private void handleParkRetry(RecoveryWorkContext context, RecoveryChain chain,
                                 RecoveryChain.ParkExpiryState state, RuntimeException failure) {
        int nextAttempt = state.retryAttempt() + 1;
        int maxRetries = this.properties.getPark().getMaxDispatchRetries();
        if (nextAttempt > maxRetries) {
            log.error("frontend receipt expiry decision failed after {} bounded retries runId={} toolCallId={} (shared recovery can retry later)",
                    maxRetries, context.runId(), state.toolCallId(), failure);
            context.complete();
            return;
        }
        Duration delay = dispatchRetryDelay(nextAttempt);
        RecoveryChain updated = chain.withParkState(System.currentTimeMillis() + delay.toMillis(),
                chain.attempt() + 1, new RecoveryChain.ParkExpiryState(state.toolCallId(), state.toolName(),
                        state.timeoutSeconds(), nextAttempt));
        log.warn("frontend receipt expiry decision failed; scheduling bounded retry {}/{} runId={} toolCallId={} delayMs={}",
                nextAttempt, maxRetries, context.runId(), state.toolCallId(), delay.toMillis(), failure);
        context.retry(updated);
    }

    private ExpiryResult claimParkedFrontendExpiry(String runId, String toolCallId, String toolName,
                                                   int timeoutSeconds, TenantUser identity) {
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot == null || RunSnapshot.isTerminal(snapshot.getStatus())) {
            log.warn("frontend receipt expiry after park skipped: run missing/terminal (no state change) runId={} toolCallId={} identity={} status={}",
                    runId, toolCallId, identity, snapshot == null ? null : snapshot.getStatus());
            return null;
        }
        PendingToolCall fresh = this.store.pendingLenient(runId, toolCallId);
        if (fresh == null || !PendingToolCall.PENDING.equals(fresh.getStatus())) {
            return null;
        }
        ExpiryResult result = expireFrontendClaimed(runId, fresh, timeoutSeconds);
        if (!result.winner()) {
            if (log.isDebugEnabled()) {
                log.debug("frontend receipt expiry after park was claimed by another writer (no state change this tick) runId={} toolCallId={}", runId, toolCallId);
            }
            return null;
        }
        return result;
    }

    private void completeParkedFrontendExpiry(String runId, String toolCallId, String toolName, int timeoutSeconds,
                                              TenantUser identity, ExpiryResult result) {
        PendingToolCall expired = result.entry();
        settleParkedToolCall(runId, expired, expired.getResultText());
        traceParkedFrontendExpiry(runId, toolCallId, toolName, timeoutSeconds, null);
        log.info("frontend receipt expired after park; entry converged runId={} toolCallId={} tool={} timeoutS={} frameState={} traceState={} (resume compensation follows; no decision, result frame or decision trace is repeated)",
                runId, toolCallId, toolName, timeoutSeconds, result.frameState(), result.traceState());
        isParkedFrontendResumeDispatched(runId, toolCallId, identity);
    }

    private boolean isParkedFrontendResumeDispatched(String runId, String toolCallId, TenantUser identity) {
        try (RunContextScope.Scope ignored = RunContextScope.open(identity)) {
            RunSnapshot snapshot = this.store.get(runId);
            if (snapshot == null || RunSnapshot.isTerminal(snapshot.getStatus())) {
                log.info("frontend expiry resume dispatch skipped: run missing/terminal runId={} toolCallId={} status={}",
                        runId, toolCallId, snapshot == null ? null : snapshot.getStatus());
                return false;
            }
            ResumeTrigger trigger = triggerResume(runId, false, true);
            if ("EXCEPTION".equals(trigger.outcome())) {
                log.warn("frontend expiry resume dispatch failed runId={} toolCallId={} outcome=EXCEPTION (unified bounded dispatch retry owns this cycle)",
                        runId, toolCallId);
                return false;
            }
            if ("RECOVERY_QUEUE_REJECTED".equals(trigger.outcome()) || "STATE_UNKNOWN".equals(trigger.outcome())) {
                log.warn("frontend expiry resume dispatch not confirmed runId={} toolCallId={} outcome={} detail={}",
                        runId, toolCallId, trigger.outcome(), trigger.detail());
                return false;
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("frontend expiry resume dispatch threw runId={} toolCallId={} outcome=EXCEPTION",
                    runId, toolCallId, ex);
            return false;
        }
    }

    private void traceParkedFrontendExpiry(String runId, String toolCallId, String toolName, int timeoutSeconds,
                                           String source) {
        try {
            if (source == null) {
                AiTrace.eventOn(runId, snapshotSessionId(runId), "frontend_parked_expired", "toolCallId", toolCallId,
                        "tool", toolName, "timeoutS", timeoutSeconds);
            } else {
                AiTrace.eventOn(runId, snapshotSessionId(runId), "frontend_parked_expired", "toolCallId", toolCallId,
                        "tool", toolName, "timeoutS", timeoutSeconds, "source", source);
            }
        } catch (RuntimeException ex) {
            log.warn("frontend expiry trace failed after decision convergence runId={} toolCallId={} source={} (resume compensation continues)",
                    runId, toolCallId, source, ex);
        }
    }

    /**
     * <b>F2：消费持久化的 {@code expiresAt}</b> —— 任一实例都可调用（运行期扫描 / 重挂 / 运维）。
     *
     * <h2>为什么需要读侧</h2>
     * park 后的到期收敛原来只有原实例进程内的定时器（{@link #scheduleParkedFrontendExpiry}）：
     * 实例被杀、或客户端重挂到别的实例时，{@code PendingToolCall.expiresAt} 虽然已经落库，
     * 却<b>没有任何读侧用它</b> —— 条目永远 {@code PENDING}，该轮永远 {@code SUSPENDED}。
     *
     * <h2>只收敛"有时限的即时前端工具"</h2>
     * 判据沿用 {@link #suspendWaitSeconds(PendingToolCall)}：确认门 / {@code generative_form} /
     * 等人型前端工具返回 {@code null}（无上限）⇒ 本方法<b>不碰</b>，无限等待语义不变。
     * 还要求 {@code expiresAt > 0 && expiresAt <= now} 且条目仍是 {@code PENDING}。
     *
     * <h2>只赢一次</h2>
     * 收敛走 {@link #expireFrontendClaimed}：先抢决策 guard（与人工决策/回灌同一把
     * {@code ai:decided} {@code HSETNX}），抢到才落库 + 发结局帧；败方什么都不写。
     * 到期是系统裁决：胜者随后派发一次续跑（与决策/回灌同一条有界派发），绝不驱动模型本身。
     *
     * <p>调用方负责该轮<b>记录身份</b>的作用域（扫描线程用 {@code RunContextScope}；
     * HTTP 重挂线程本来就有身份）；本方法在读取到记录后，从 pending 评估、到期决策到续跑派发
     * 统一进入快照身份+语言作用域。读失败/写失败只留日志、不改变任何状态。
     *
     * @return 本拍由本实例收敛的条目数（0 = 没有到期条目，或都已被别的写者取得）
     */
    public int convergeExpiredParkedFrontend(String runId) {
        if (StringUtils.isBlank(runId)) {
            return 0;
        }
        RunSnapshot snapshot;
        try {
            snapshot = this.store.get(runId);
        } catch (RuntimeException ex) {
            log.warn("park expiry convergence could not read snapshot (not consumed this tick; retry next tick) runId={}",
                    runId, ex);
            return 0;
        }
        if (snapshot == null || !isConversationVersionCurrent(snapshot)) {
            return 0;
        }
        try (RunContextScope.Scope ignored = RunContextScope.open(
                new TenantUser(snapshot.getTenantId(), snapshot.getUserId()), snapshot.getLanguage())) {
            return convergeExpiredFrontend(runId);
        }
    }

    private int convergeExpiredFrontend(String runId) {
        List<PendingToolCall> pendings;
        try {
            pendings = this.store.pendingsLenient(runId);
        } catch (RuntimeException ex) {
            log.warn("park expiry convergence could not read pending entry (not consumed this tick; retry next tick) runId={}", runId, ex);
            return 0;
        }
        long now = System.currentTimeMillis();
        int converged = 0;
        List<String> convergedToolCallIds = new ArrayList<>();
        for (PendingToolCall pending : pendings) {
            if (hasConvergedExpiredFrontendEntry(runId, pending, now)) {
                converged++;
                if (StringUtils.isNotBlank(pending.getToolCallId())) {
                    convergedToolCallIds.add(pending.getToolCallId());
                }
            }
        }
        if (converged > 0) {
            // 到期是系统裁决：条目已收敛，这一轮必须继续。同一轮的多张卡共用一次派发
            // （租约/会话门会挡住重复驱动，但没必要多打几拍）。
            log.info("park expiry convergence done runId={} entries={} (resume compensation follows; no decision is repeated)",
                    runId, converged);
            TenantUser identity = recordIdentityNow(runId);
            if (isParkedFrontendResumeDispatched(runId, null, identity)) {
                cancelConvergedParkWork(runId, identity, convergedToolCallIds);
            }
        }
        return converged;
    }

    private void cancelConvergedParkWork(String runId, TenantUser identity, List<String> toolCallIds) {
        if (this.recoveryWorkQueue == null || identity == null) {
            return;
        }
        for (String toolCallId : toolCallIds) {
            boolean cancelled = this.recoveryWorkQueue.isChainCancelled(identity, runId,
                    RecoveryChain.PARK_CHAIN_PREFIX + toolCallId, RecoveryChain.STATIC_GENERATION);
            log.info("park expiry convergence cancelled shared park work runId={} toolCallId={} cancelled={}",
                    runId, toolCallId, cancelled);
        }
    }

    private boolean hasConvergedExpiredFrontendEntry(String runId, PendingToolCall pending, long now) {
        if (!PendingToolCall.PENDING.equals(pending.getStatus())
                || !PendingToolCall.KIND_FRONTEND.equals(pending.getKind())) {
            return false;
        }
        Long expiresAt = pending.getExpiresAt();
        if (expiresAt == null || expiresAt <= 0L || expiresAt > now) {
            return false;
        }
        Integer timeoutSeconds = suspendWaitSeconds(pending);
        if (timeoutSeconds == null) {
            // 确认门 / 表单：等的是人，没有上限 —— 到期字段（若有）不作数。
            return false;
        }
        String toolCallId = pending.getToolCallId();
        String toolName = pending.getName();
        try {
            ExpiryResult result = expireFrontendClaimed(runId, pending, timeoutSeconds);
            if (!result.winner()) {
                return false;
            }
            PendingToolCall expired = result.entry();
            settleParkedToolCall(runId, expired, expired.getResultText());
            traceParkedFrontendExpiry(runId, toolCallId, toolName, timeoutSeconds, "converge");
            if (log.isDebugEnabled()) {
                log.debug("park expiry entry converged by this instance runId={} toolCallId={} tool={} timeoutS={}", runId, toolCallId, toolName, timeoutSeconds);
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("park expiry entry convergence was not confirmed (shared recovery can retry next tick) runId={} toolCallId={}", runId,
                    toolCallId, ex);
            return false;
        }
    }

    private Map<String, Object> heartbeatData(String runId, PendingToolCall pending, boolean confirm,
                                              Integer timeoutSeconds, long waitedSeconds) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("runId", runId);
        data.put("suspendKind", confirm ? "confirm" : "frontend-tool");
        data.put("toolCallId", pending.getToolCallId());
        data.put("name", pending.getName());
        data.put("status", pending.getStatus());
        data.put("waitedSeconds", String.valueOf(waitedSeconds));
        // 无上限的挂起（确认门 / generative_form）报 null：前端据此不武装倒计时
        data.put("timeoutSeconds", timeoutSeconds);
        return data;
    }

    // ── 提交侧（HTTP 端点调用） ────────────────────────────────────────────

    public enum Outcome {

        ACCEPTED, DUPLICATE, NOT_FOUND,

        /**
         * 错入口（入口 kind 校验批）：条目存在，但 {@code kind} 与本入口要求的种类不符
         * （{@code /confirm} 只收 {@code CONFIRM}，{@code /frontend-tool-result} 只收 {@code FRONTEND}）。
         *
         * <p><b>什么都没变</b>：不写状态、不占决策 guard、不发回执帧、不唤醒 —— 错入口的请求
         * 不该在条目上留下任何痕迹（否则"人没点过"会被写成"人批准了"）。
         */
        TOOL_KIND_MISMATCH,

        /**
         * 回灌被安全闸拒绝（DC-15）：状态<b>未变</b>（仍 {@code PENDING}），挂起继续等待
         * —— 前端可修正后重试，或改以 {@code cancelled=true} 放弃。裁定理由见
         * {@link Submission#verdict()}。
         */
        REJECTED

    }

    /**
     * 一次外部输入的处理结果。
     *
     * @param outcome       结局（ACCEPTED / DUPLICATE / NOT_FOUND / REJECTED）
     * @param pending       落库后的条目（NOT_FOUND 时为 null；REJECTED 时为<b>未改动</b>的原条目）
     * @param woke          是否唤醒了本进程内正在等待的闸门（false 说明等待方在<b>另一个进程</b>或已死，
     *                      由续跑接手）
     * @param verdict       安全闸的裁定（仅 {@link Outcome#REJECTED} 时非空）
     * @param resumeTrigger 死卡兜底的续跑触发结果（T3-6a；随响应体回给调用方，只读信息）
     */
    public record Submission(@JsonProperty("outcome") Outcome outcome,
                             @JsonProperty("pending") PendingToolCall pending, @JsonProperty("woke") boolean woke,
                             @JsonProperty("verdict") FrontendToolGuard.Verdict verdict,
                             @JsonProperty("resumeTrigger") ResumeTrigger resumeTrigger) {

        /**
         * 非续跑分支的便捷构造：不涉及续跑触发。
         */
        public Submission(Outcome outcome, PendingToolCall pending, boolean woke, FrontendToolGuard.Verdict verdict) {
            this(outcome, pending, woke, verdict, ResumeTrigger.notApplicable());
        }
    }

    /**
     * 续跑触发的结果（T3-6a）。
     *
     * <p><b>为什么 outcome 是"投递结论"而不是"续跑结论"</b>（A9）：触发动作是<b>异步</b>的
     * （HTTP 线程必须立即返回），此刻 {@code ResumeService.resume} 的真实结局还不存在。
     * 真实的续跑结局（{@code ACCEPTED}/{@code ALREADY_RUNNING}/{@code PENDING_UNRESOLVED}/
     * {@code POOL_SATURATED}/异常）由触发任务在执行时打 INFO 日志留痕；
     * 本记录只回答"这次外部输入有没有把续跑派出去、没派出是因为什么"，这正是调用方与排障需要知道的。
     *
     * @param triggered 是否已把续跑动作派给轻量执行器
     * @param outcome   投递结论（机器可读；见 {@link #maybeTriggerResume} 的取值表）
     * @param detail    人读补充（可空）
     */
    public record ResumeTrigger(@JsonProperty("triggered") boolean triggered,
                                @JsonProperty("outcome") String outcome, @JsonProperty("detail") String detail) {

        public static ResumeTrigger notApplicable() {
            return new ResumeTrigger(false, "NOT_APPLICABLE", null);
        }

        private static ResumeTrigger skipped(String outcome, String detail) {
            return new ResumeTrigger(false, outcome, detail);
        }

        private static ResumeTrigger dispatched() {
            return new ResumeTrigger(true, "SCHEDULED", null);
        }
    }

    /**
     * 人工决策（写入 + 结构化留痕）：语义与 {@link #doSubmitDecision} 逐字相同，
     * 本方法只多一件事 —— 无论结局（含 {@code NOT_FOUND}/{@code DUPLICATE}）都落一行
     * {@code event=approval_decided}，让"有人点过、但没生效"这类形态在日志里也有痕迹。
     */
    public Submission submitDecision(String runId, String toolCallId, boolean approved, String reason) {
        return submitDecision(runId, toolCallId, approved, reason, null, null);
    }

    public Submission submitDecision(String runId, String toolCallId, boolean approved, String reason,
                                     ExportJobInput input) {
        return submitDecision(runId, toolCallId, approved, reason, input, null);
    }

    /**
     * 人工决策入口（含 {@code start_precheck} 批准的导入提交候选）：候选只在批准该宿主工具时消费，
     * 规范化后写进同一 {@code pending.preflight.submission}，随批准事实原子落库。
     */
    public Submission submitDecision(String runId, String toolCallId, boolean approved, String reason,
                                     ExportJobInput input, ImportPrepareSubmission importSubmission) {
        return submitDecision(runId, toolCallId, approved, reason, input, importSubmission, null);
    }

    public Submission submitDecision(String runId, String toolCallId, boolean approved, String reason,
                                     ExportJobInput input, ImportPrepareSubmission importSubmission,
                                     ReviewSubmission reviewSubmission) {
        if (!isConversationVersionCurrent(runId)) {
            return new Submission(Outcome.REJECTED, null, false, null);
        }
        Submission submission = doSubmitDecision(runId, toolCallId, approved, reason, input, importSubmission,
                reviewSubmission);
        traceDecision(runId, toolCallId, approved ? "approve" : "reject", submission.pending(),
                String.valueOf(submission.outcome()), "user");
        return submission;
    }

    /**
     * 人工决策：<b>抢决策 guard</b> → 先写 Redis，再发回执帧，最后唤醒（帧先于它唤起的后果）。
     * 重复提交按状态幂等拒绝（SP-01d V-d2B）。
     *
     * <p><b>入口 kind（入口 kind 校验批）</b>：本入口只改写 {@code kind=CONFIRM} 的条目。
     * 前端工具的 toolCallId 发到这里 ⇒ {@link Outcome#TOOL_KIND_MISMATCH}，条目不变
     * （详见 {@link #kindMismatch}）；判定在 PENDING 之前，故"错入口 + 已决"报 mismatch，
     * "正确 kind + 已决"仍是 DUPLICATE。
     *
     * <h2>R4：全集群唯一写者</h2>
     * {@code decided} guard 与完整 pending 载荷由同槽 Lua 原子写入；脚本复核当前条目仍为
     * {@code PENDING} 且没有 claim/执行证据，因此本地 {@code submitLock} 只负责后续帧序，
     * 不再承担跨实例决策互斥。
     *
     * <p><b>失败/已决分支不写 guard</b>：{@code NOT_FOUND} 与"条目已非 PENDING"（旧客户端/取消/
     * 超时先到）都不该占用 guard，否则一条本不该被决的卡会被永久判成"已决"。
     *
     * <p><b>{@code claim == null} 的处理</b>：真实 {@link RunStore} 永远返回结论或抛异常；
     * 只有<b>未实现该口的替身</b>（既有 {@code mock(RunStore.class)} 用例）会返回 null。
     * 此时按"本次抢到"继续 —— 语义回落到"实例内互斥"口径，而不是把一次合法提交
     * 打成 NPE。这是刻意的降级分支，不是给生产路径留的后门。
     */
    private Submission doSubmitDecision(String runId, String toolCallId, boolean approved, String reason,
                                        ExportJobInput input, ImportPrepareSubmission importSubmission,
                                        ReviewSubmission reviewSubmission) {
        PendingToolCall pending = pendingForWrite(runId, toolCallId);
        if (pending == null) {
            return new Submission(Outcome.NOT_FOUND, null, false, null);
        }
        if (isKindMismatch(pending, PendingToolCall.KIND_CONFIRM, "confirm")) {
            return new Submission(Outcome.TOOL_KIND_MISMATCH, pending, false, null);
        }
        Submission importDecision = handleImportDecision(runId, toolCallId, approved, pending, importSubmission);
        if (importDecision != null) {
            return importDecision;
        }
        if (!PendingToolCall.PENDING.equals(pending.getStatus())) {
            return new Submission(Outcome.DUPLICATE, pending, false, null);
        }
        if (approved && isCancelConfirmed(runId)) {
            log.warn("confirm approval refused: run already cancelled runId={} toolCallId={} (no approve, no claim)",
                    runId, toolCallId);
            return new Submission(Outcome.DUPLICATE, pending, false, null);
        }
        rejectUnexpectedImportSubmission(runId, pending, approved, importSubmission);
        rejectUnexpectedReviewSubmission(runId, pending, approved, reviewSubmission);
        rejectReviewExportInput(runId, pending, approved, input);
        ExportSubmission exportSubmission = prepareExportIfApproved(runId, pending, approved, input);
        Submission reviewDecision = handleReviewSubmission(runId, pending, approved, reviewSubmission);
        if (reviewDecision != null) {
            return reviewDecision;
        }
        applyPendingDecision(runId, pending, approved, reason);
        RunStore.DecisionClaim claim = applyDecisionClaim(runId, pending, exportSubmission);
        if (claim != null && !claim.won()) {
            return convergeOnDecided(runId, toolCallId, claim.recorded());
        }
        return completeDecision(runId, toolCallId, pending, approved, claim);
    }

    private Submission handleImportDecision(String runId, String toolCallId, boolean approved,
                                            PendingToolCall pending, ImportPrepareSubmission importSubmission) {
        if (!AiToolNames.START_PRECHECK.equals(pending.getName()) || !approved) {
            return null;
        }
        if (pending.isCommitting()) {
            return resolveImportCommitting(runId, toolCallId, pending, importSubmission);
        }
        if (PendingToolCall.APPROVED.equals(pending.getStatus()) && this.importSubmissions != null
                && importSubmission != null) {
            ImportSubmissionService.AcceptResult duplicate = this.importSubmissions.accept(runId, pending,
                    importSubmission);
            if (duplicate.outcome() == ImportSubmissionService.Outcome.IDEMPOTENT) {
                return new Submission(Outcome.ACCEPTED, duplicate.pending(), false, null,
                        maybeTriggerResume(runId, false));
            }
            return new Submission(Outcome.DUPLICATE, duplicate.pending(), false, null);
        }
        if (!PendingToolCall.PENDING.equals(pending.getStatus())) {
            return null;
        }
        requireImportSubmission(runId, pending, importSubmission);
        return submitImportApproval(runId, toolCallId, pending, importSubmission);
    }

    private static void rejectReviewExportInput(String runId, PendingToolCall pending, boolean approved,
                                                ExportJobInput input) {
        if (approved && AiToolNames.START_REVIEW.equals(pending.getName()) && input != null) {
            log.warn("export input is not accepted for start_review runId={} toolCallId={}", runId,
                    pending.getToolCallId());
            throw new IllegalArgumentException("Export input is not accepted for start_review");
        }
    }

    private ExportSubmission prepareExportIfApproved(String runId, PendingToolCall pending, boolean approved,
                                                     ExportJobInput input) {
        if (approved && AiToolNames.START_EXPORT.equals(pending.getName())) {
            return prepareExportConfirmation(runId, pending, input);
        }
        return null;
    }

    private Submission handleReviewSubmission(String runId, PendingToolCall pending, boolean approved,
                                              ReviewSubmission reviewSubmission) {
        if (!approved || !AiToolNames.START_REVIEW.equals(pending.getName())) {
            return null;
        }
        FrontendToolGuard.Verdict rejection = prepareStartReviewConfirmation(runId, pending, reviewSubmission);
        return rejection == null ? null : new Submission(Outcome.REJECTED, pending, false, rejection);
    }

    private RunStore.DecisionClaim applyDecisionClaim(String runId, PendingToolCall pending,
                                                      ExportSubmission exportSubmission) {
        if (exportSubmission != null) {
            return this.store.tryApplyExportDecision(runId, pending,
                    ExportFilterDraftStore.confirmedKey(runId, pending.getToolCallId()),
                    ExportFilterDraftStore.latestKey(exportSubmission.taskId()));
        }
        return this.store.tryApplyDecision(runId, pending);
    }

    private Submission completeDecision(String runId, String toolCallId, PendingToolCall pending, boolean approved,
                                        RunStore.DecisionClaim claim) {
        boolean woke;
        synchronized (submitLockFor(runId)) {
            if (claim == null) {
                this.store.putPending(runId, pending);
            }
            this.registry.of(runId).confirmDecision(pending, approved ? "approve" : "reject", pending.getReason(), 0L);
            woke = isSignalDelivered(runId, toolCallId);
        }
        afterDecisionReceipt(runId);
        if (!approved && AiToolNames.START_PRECHECK.equals(pending.getName())) {
            cleanupRejectedImport(runId, pending.getToolCallId());
        }
        if (!approved && canPublishRequestsAheadOfLoop()) {
            settleParkedToolCall(runId, pending, pending.getResultText());
        }
        return new Submission(Outcome.ACCEPTED, pending, woke, null, maybeTriggerResume(runId, woke));
    }

    private Submission submitImportApproval(String runId, String toolCallId, PendingToolCall pending,
                                            ImportPrepareSubmission importSubmission) {
        if (this.importSubmissions == null) {
            throw new IllegalStateException("Import acceptance service is unavailable");
        }
        verifyImportPreparationBaseline(runId, pending, importSubmission);
        ImportSubmissionService.AcceptResult result;
        try {
            result = this.importSubmissions.accept(runId, pending, importSubmission);
        } catch (RuntimeException ex) {
            if (!(ex instanceof ImportSubmissionService.ImportDecisionConflictException)) {
                throw ex;
            }
            PendingToolCall current = this.store.pending(runId, toolCallId);
            return new Submission(Outcome.DUPLICATE, current == null ? pending : current, false, null);
        }
        if (result.outcome() == ImportSubmissionService.Outcome.COMMITTED) {
            return emitImportCommitted(runId, toolCallId, result.pending());
        }
        if (result.outcome() == ImportSubmissionService.Outcome.IDEMPOTENT) {
            return new Submission(Outcome.ACCEPTED, result.pending(), false, null,
                    maybeTriggerResume(runId, false));
        }
        return new Submission(Outcome.DUPLICATE, result.pending(), false, null);
    }

    private Submission resolveImportCommitting(String runId, String toolCallId, PendingToolCall pending,
                                               ImportPrepareSubmission importSubmission) {
        if (this.importSubmissions == null) {
            throw new IllegalStateException("Import acceptance service is unavailable");
        }
        ImportSubmissionService.AcceptResult result = this.importSubmissions.accept(runId, pending,
                importSubmission);
        if (result.outcome() == ImportSubmissionService.Outcome.IDEMPOTENT) {
            return new Submission(Outcome.ACCEPTED, result.pending(), false, null,
                    maybeTriggerResume(runId, false));
        }
        if (result.outcome() == ImportSubmissionService.Outcome.COMMITTED) {
            return emitImportCommitted(runId, toolCallId, result.pending());
        }
        return new Submission(Outcome.DUPLICATE, result.pending(), false, null);
    }

    private Submission emitImportCommitted(String runId, String toolCallId, PendingToolCall pending) {
        markDecisionRecoveryDue(runId);
        boolean woke;
        synchronized (submitLockFor(runId)) {
            this.registry.of(runId).confirmDecision(pending, "approve", pending.getReason(), 0L);
            woke = isSignalDelivered(runId, toolCallId);
        }
        afterDecisionReceipt(runId);
        return new Submission(Outcome.ACCEPTED, pending, woke, null, maybeTriggerResume(runId, woke));
    }

    private void cleanupRejectedImport(String runId, String toolCallId) {
        if (this.importSubmissions == null) {
            return;
        }
        try {
            this.importSubmissions.cleanupToolCandidates(runId, toolCallId);
        } catch (RuntimeException ex) {
            log.warn("import candidate cleanup after rejection failed runId={} toolCallId={}", runId, toolCallId,
                    ex);
        }
    }

    private void verifyImportPreparationBaseline(String runId, PendingToolCall pending,
                                                 ImportPrepareSubmission importSubmission) {
        if (this.preflight == null) {
            this.importSubmissions.cleanupRejectedSubmission(runId, pending.getToolCallId(), importSubmission);
            log.warn("import preflight service is unavailable before approval; confirmation refused runId={} toolCallId={}",
                    runId, pending.getToolCallId());
            throw new IllegalArgumentException("Import preflight is unavailable; confirmation refused");
        }
        RunSnapshot snapshot = this.store.get(runId);
        AiContext context = snapshot == null ? AiContext.empty() : AiContext.fromMap(snapshot.getContext());
        Map<String, Object> stored = pending.getPreflight();
        Object storedHash = stored == null ? null : stored.get("reportHash");
        ToolPreflightService.PreflightReport preparation = this.preflight.inspectStartPrecheckPreparation(
                pending.getArguments(), context);
        if (preparation == null || !preparation.pass() || storedHash == null
                || ObjectUtils.notEqual(String.valueOf(storedHash), preparation.reportHash())) {
            this.importSubmissions.cleanupRejectedSubmission(runId, pending.getToolCallId(), importSubmission);
            log.warn("import preparation baseline changed before approval; confirmation refused runId={} toolCallId={}",
                    runId, pending.getToolCallId());
            throw new IllegalArgumentException("Import preparation baseline changed; confirmation must be refreshed");
        }
    }

    private void applyPendingDecision(String runId, PendingToolCall pending, boolean approved, String reason) {
        String decidedStatus = approved ? PendingToolCall.APPROVED : PendingToolCall.REJECTED;
        pending.setStatus(decidedStatus);
        pending.setReason(StringUtils.isBlank(reason)
                ? (approved ? "用户在确认门中批准" : "用户在确认门中拒绝") : reason);
        pending.setExecuted(false);
        pending.setExecutedBy(null);
        pending.setResolvedAtMs(System.currentTimeMillis());
        if (!approved) {
            pending.setOutcome(ToolOutcome.REJECTED.wire());
            pending.setCode(ToolOutcome.CODE_REJECTED);
            pending.setResultText("用户拒绝了该操作，工具未执行。拒绝原因：" + pending.getReason());
        } else {
            pending.setOutcome(null);
            pending.setCode(null);
        }
        markDecisionRecoveryDue(runId);
    }

    private ExportSubmission prepareExportConfirmation(String runId, PendingToolCall pending, ExportJobInput input) {
        try {
            ToolPreflightService.SchemaSnapshotContext schemaContext = this.preflight == null ? null
                    : this.preflight.newSchemaSnapshotContext();
            ExportSubmission prepared = writeExportSubmission(runId, pending, input, schemaContext);
            ExportFilterDraftStore.Draft confirmed = this.exportFilterDraftStore.confirm(prepared.sessionId(), runId,
                    pending.getToolCallId());
            assertConfirmedDraft(prepared.taskId(), prepared.written(), confirmed);
            refreshExportDraft(runId, pending, confirmed, schemaContext);
            return prepared;
        } catch (RuntimeException ex) {
            RunSnapshot snapshot = null;
            try {
                snapshot = this.store.get(runId);
            } catch (RuntimeException snapshotFailure) {
                ex.addSuppressed(snapshotFailure);
            }
            AiContext context = snapshot == null ? AiContext.empty() : AiContext.fromMap(snapshot.getContext());
            RunContextRefresher.ExportFilterDraftWriteException failure =
                    RunContextRefresher.exportFilterDraftWriteFailure(context, ex);
            boolean blockedContextWritten = false;
            if (snapshot != null) {
                try {
                    blockedContextWritten = this.store.isContextUpdatedIfSuspended(snapshot, failure.context().toMap());
                } catch (RuntimeException casFailure) {
                    failure.addSuppressed(casFailure);
                    log.warn(
                            "export filter draft write failed; blocked context CAS failed runId={} toolCallId={}",
                            runId, pending.getToolCallId(), casFailure);
                }
            }
            if (blockedContextWritten) {
                log.warn("export filter draft write failed; blocked context saved runId={} toolCallId={}", runId,
                        pending.getToolCallId(), failure);
            } else {
                log.warn(
                        "export filter draft write failed; blocked context not saved (snapshot changed or context CAS failed) runId={} toolCallId={}",
                        runId, pending.getToolCallId(), failure);
            }
            throw failure;
        }
    }

    /**
     * {@code importSubmission} 只允许随 {@code start_precheck} 的批准携带；拒绝/取消与其它工具携带即拒绝
     * （不沉默消费，也不改写条目）。
     */
    private void rejectUnexpectedImportSubmission(String runId, PendingToolCall pending, boolean approved,
                                                  ImportPrepareSubmission importSubmission) {
        if (importSubmission == null) {
            return;
        }
        if (!approved || !AiToolNames.START_PRECHECK.equals(pending.getName())) {
            log.warn("import submission is only accepted when approving start_precheck runId={} toolCallId={} tool={} approved={}",
                    runId, pending.getToolCallId(), pending.getName(), approved);
            throw new IllegalArgumentException("Import submission is only accepted when approving start_precheck");
        }
    }

    private void rejectUnexpectedReviewSubmission(String runId, PendingToolCall pending, boolean approved,
                                                  ReviewSubmission reviewSubmission) {
        if (reviewSubmission == null) {
            return;
        }
        if (!approved || !AiToolNames.START_REVIEW.equals(pending.getName())) {
            log.warn("review submission is only accepted when approving start_review runId={} toolCallId={} tool={} approved={}",
                    runId, pending.getToolCallId(), pending.getName(), approved);
            throw new IllegalArgumentException("Review submission is only accepted when approving start_review");
        }
    }

    /**
     * 批准 {@code start_review} 前的提交校验与写回：只接受白名单 {@code reviewerId}，仅接受
     * READY 的首次可分配状态；已分配等重复提交按 {@code REVIEW_STATE_INVALID} 等既有冲突码拒绝，
     * 不幂等成功。核对卡片基线未漂移并重算批准时预检；成功后把规范化参数与预检写回 pending，
     * 业务拒绝保持 pending 未消费并保留真实错误码。
     */
    private FrontendToolGuard.Verdict prepareStartReviewConfirmation(String runId, PendingToolCall pending,
                                                                     ReviewSubmission reviewSubmission) {
        if (reviewSubmission == null) {
            return reviewRejection(ErrorCodes.REVIEWER_INVALID, "reviewerId is required");
        }
        if (reviewSubmission.hasUnknownFields()) {
            return reviewRejection(ErrorCodes.REVIEWER_INVALID,
                    "reviewSubmission contains fields outside the whitelist");
        }
        if (reviewSubmission.hasReviewerIdTypeError()) {
            return reviewRejection(ErrorCodes.REVIEWER_INVALID, "reviewerId must be a string");
        }
        Long reviewerId = ReviewAssignmentForm.parseReviewerId(reviewSubmission.reviewerId());
        if (reviewerId == null) {
            return reviewRejection(ErrorCodes.REVIEWER_INVALID,
                    "reviewerId must be a positive decimal integer string");
        }
        if (ReviewAssignmentForm.hasBusinessArguments(pending.getArguments())) {
            return reviewRejection(ErrorCodes.REVIEW_STATE_INVALID,
                    "start_review does not accept model business arguments");
        }
        RunSnapshot snapshot = this.store.get(runId);
        TenantUser current = RequestContextUtils.currentOrNull();
        if (snapshot == null || current == null || snapshot.getTenantId() == null || snapshot.getUserId() == null
                || ObjectUtils.notEqual(current.tenantId(), snapshot.getTenantId())
                || ObjectUtils.notEqual(current.userId(), snapshot.getUserId())) {
            return reviewRejection(ErrorCodes.REVIEW_STATE_INVALID,
                    "Review submission identity or run is not authoritative");
        }
        AiContext context = AiContext.fromMap(snapshot.getContext());
        Long taskId = context.getTaskId();
        if (taskId == null || taskId <= 0L) {
            return reviewRejection(ErrorCodes.REVIEW_STATE_INVALID, "Current task is missing");
        }
        Map<String, Object> stored = pending.getPreflight();
        if (!hasReviewBaseline(stored, taskId, null)) {
            return reviewRejection(ErrorCodes.REVIEW_STATE_INVALID,
                    "Review confirmation baseline is invalid or stale");
        }
        if (this.reviewService == null || this.preflight == null) {
            return reviewRejection(ErrorCodes.REVIEW_STATE_INVALID, "Review assignment service is unavailable");
        }
        return applyStartReviewApproval(pending, reviewerId, context, taskId, stored);
    }

    private FrontendToolGuard.Verdict applyStartReviewApproval(PendingToolCall pending, Long reviewerId,
                                                               AiContext context, Long taskId,
                                                               Map<String, Object> stored) {
        try {
            ReviewService.AssignmentInspection inspection = this.reviewService.inspectAssignment(taskId, reviewerId);
            ToolPreflightService.PreflightReport report = this.preflight.inspectStartReviewConfirmation(
                    context, reviewerId);
            if (report == null || !report.pass()) {
                return reviewRejection(reviewReportFailureCode(report), "Review submission preflight failed");
            }
            Long precheckId = inspection.precheck() == null ? null : inspection.precheck().getId();
            if (!hasReviewBaseline(stored, taskId, precheckId) || !hasMatchingReviewOptions(stored, report.target())) {
                return reviewRejection(ErrorCodes.REVIEW_STATE_INVALID,
                        "Review confirmation baseline changed before approval");
            }
            Map<String, Object> refreshed = new LinkedHashMap<>(report.asMap());
            refreshed.put(ReviewAssignmentForm.PREFLIGHT_SUBMISSION_KEY,
                    ReviewAssignmentForm.submissionMap(reviewerId));
            pending.setPreflight(refreshed);
            return null;
        } catch (CodedIllegalArgumentException ex) {
            log.warn("start_review approval rejected by argument rule toolCallId={} code={}",
                    pending.getToolCallId(), ex.getCode(), ex);
            return reviewRejection(ex.getCode(), StringUtils.defaultIfBlank(ex.getMessage(), ex.getCode()));
        } catch (ConflictException ex) {
            log.warn("start_review approval rejected by task state toolCallId={} code={}",
                    pending.getToolCallId(), ex.getCode(), ex);
            return reviewRejection(ex.getCode(), StringUtils.defaultIfBlank(ex.getMessage(), ex.getCode()));
        }
    }

    private static FrontendToolGuard.Verdict reviewRejection(String code, String message) {
        List<String> reasons = List.of(StringUtils.defaultString(message));
        return new FrontendToolGuard.Verdict(false, code, StringUtils.defaultString(message), reasons, List.of());
    }

    private static boolean hasReviewBaseline(Map<String, Object> stored, Long taskId, Long precheckId) {
        Map<String, Object> review = reviewTargetOf(stored);
        if (review == null || taskId == null) {
            return false;
        }
        if (!Objects.equals(String.valueOf(taskId), String.valueOf(review.get("taskId")))) {
            return false;
        }
        return precheckId == null || Objects.equals(String.valueOf(precheckId),
                String.valueOf(review.get("precheckJobId")));
    }

    private static boolean hasMatchingReviewOptions(Map<String, Object> stored, Map<String, Object> freshTarget) {
        Map<String, Object> storedReview = reviewTargetOf(stored);
        Map<String, Object> freshReview = freshTarget == null ? null : reviewTargetOf(Map.of("target", freshTarget));
        return storedReview != null && freshReview != null
                && Objects.equals(storedReview.get("options"), freshReview.get("options"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> reviewTargetOf(Map<String, Object> preflight) {
        Object target = preflight == null ? null : preflight.get("target");
        Object review = target instanceof Map<?, ?> targetMap ? targetMap.get("review") : null;
        return review instanceof Map<?, ?> reviewMap ? (Map<String, Object>) reviewMap : null;
    }

    private static String reviewReportFailureCode(ToolPreflightService.PreflightReport report) {
        if (report != null) {
            for (ToolPreflightService.PreflightReport.Check check : report.checks()) {
                Object code = check.args() == null ? null : check.args().get("errorCode");
                if (code instanceof String text && StringUtils.isNotBlank(text)) {
                    return text;
                }
            }
        }
        return ErrorCodes.REVIEW_STATE_INVALID;
    }

    /**
     * 批准 {@code start_precheck} 必须携带 {@code importSubmission}：缺省即拒绝（不写决策、不改条目），
     * 不存在"无候选也放行"的分支 —— 否则会出现"已批准但提交值缺失、只读卡无法恢复"的不一致状态。
     */
    private void requireImportSubmission(String runId, PendingToolCall pending,
                                         ImportPrepareSubmission importSubmission) {
        if (importSubmission != null) {
            return;
        }
        log.warn("import submission is required when approving start_precheck runId={} toolCallId={}",
                runId, pending.getToolCallId());
        throw new IllegalArgumentException("Import submission is required when approving start_precheck");
    }

    private ExportSubmission writeExportSubmission(String runId, PendingToolCall pending, ExportJobInput input,
                                                   ToolPreflightService.SchemaSnapshotContext schemaContext) {
        Long taskId = ToolTargetResolver.taskIdOf(pending.getArguments());
        String sessionId = snapshotSessionId(runId);
        ExportFilterDraftStore.Draft current = this.exportFilterDraftStore == null ? null
                : this.exportFilterDraftStore.read(sessionId, runId);
        ExportJobInput pendingInput = ToolPreflightService.readExportInput(pending.getArguments());
        assertExportSubmission(taskId, current, input, pendingInput);
        validateExportSubmission(runId, pending, input, schemaContext);
        ExportFilterDraftStore.Draft written = this.exportFilterDraftStore.write(sessionId, runId, input.items());
        if (written == null || written.revision() != current.revision() + 1L
                || !hasSameDefinitions(current.items(), written.items())) {
            throw new IllegalStateException("Export filter draft revision changed during confirmation");
        }
        return new ExportSubmission(taskId, sessionId, written);
    }

    private void validateExportSubmission(String runId, PendingToolCall pending, ExportJobInput input,
                                          ToolPreflightService.SchemaSnapshotContext schemaContext) {
        if (this.preflight == null) {
            return;
        }
        String candidate = ToolPreflightService.confirmedExportArguments(pending.getArguments(),
                new ExportFilterDraftStore.Draft(input.items(), input.revision()));
        RunSnapshot snapshot = this.store.get(runId);
        AiContext context = snapshot == null ? AiContext.empty() : AiContext.fromMap(snapshot.getContext());
        ToolPreflightService.ExportStepPolicy policy = exportStepPolicy(runId, pending);
        ToolPreflightService.PreflightReport report = schemaContext == null
                ? this.preflight.inspect(pending.getName(), candidate, context, policy)
                : this.preflight.inspect(pending.getName(), candidate, context, policy, schemaContext);
        if (report == null || !report.pass()) {
            throw new IllegalArgumentException("Export filter submission values are invalid");
        }
    }

    private void refreshExportDraft(String runId, PendingToolCall pending, ExportFilterDraftStore.Draft written,
                                    ToolPreflightService.SchemaSnapshotContext schemaContext) {
        if (this.preflight == null) {
            pending.setArguments(ToolPreflightService.confirmedExportArguments(pending.getArguments(), written));
            return;
        }
        RunSnapshot snapshot = this.store.get(runId);
        AiContext context = snapshot == null ? AiContext.empty() : AiContext.fromMap(snapshot.getContext());
        ToolPreflightService.ExportStepPolicy policy = exportStepPolicy(runId, pending);
        if (schemaContext == null) {
            this.preflight.refreshConfirmedExport(pending, context, written, policy);
        } else {
            this.preflight.refreshConfirmedExport(pending, context, written, policy, schemaContext);
        }
    }

    /**
     * 只有服务端 RunStore 中身份精确匹配的宿主启动卡，才允许配置选择后仍停留 {@code SELECT_DEFS}
     * 直接进入筛选/启动；其余（含模型直调）一律只认执行步骤。
     */
    private ToolPreflightService.ExportStepPolicy exportStepPolicy(String runId, PendingToolCall pending) {
        return ExportStartForm.isHostLaunchPending(this.store, runId, pending)
                ? ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION
                : ToolPreflightService.ExportStepPolicy.EXPORT_ONLY;
    }

    private record ExportSubmission(long taskId, String sessionId, ExportFilterDraftStore.Draft written) {
    }

    private static void assertExportSubmission(Long taskId, ExportFilterDraftStore.Draft current,
                                               ExportJobInput input, ExportJobInput pendingInput) {
        if (taskId == null || current == null || input == null || ObjectUtils.notEqual(pendingInput.taskId(), taskId)
                || ObjectUtils.notEqual(input.taskId(), taskId) || input.revision() != current.revision()
                || pendingInput.revision() != current.revision()
                || !hasSameDefinitions(current.items(), input.items())
                || !hasSameDefinitions(current.items(), pendingInput.items())
                || !ToolPreflightService.exportFingerprint(taskId, current.items())
                .equals(pendingInput.fingerprint())
                || !ToolPreflightService.exportFingerprint(taskId, current.items())
                .equals(input.fingerprint())) {
            throw new IllegalArgumentException("Export filter submission does not match the pending draft");
        }
    }

    private static void assertConfirmedDraft(long taskId, ExportFilterDraftStore.Draft written,
                                             ExportFilterDraftStore.Draft confirmed) {
        if (confirmed == null || confirmed.revision() != written.revision()
                || !ToolPreflightService.exportFingerprint(taskId, written.items())
                .equals(ToolPreflightService.exportFingerprint(taskId, confirmed.items()))) {
            throw new IllegalStateException("Confirmed export filter draft does not match the submitted values");
        }
    }

    private static boolean hasSameDefinitions(List<ExportJobInput.Item> expected, List<ExportJobInput.Item> actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (CollectionUtils.isEmpty(expected) && CollectionUtils.isEmpty(actual)) {
            return true;
        }
        if (CollectionUtils.size(expected) != CollectionUtils.size(actual)) {
            return false;
        }
        for (int index = 0; index < CollectionUtils.size(expected); index++) {
            if (ObjectUtils.notEqual(expected.get(index).defCode(), actual.get(index).defCode())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 决策落地的<b>唯一</b>结构化日志出口（日志链路批）：{@code event=approval_decided}。
     *
     * <p>四个决策来源（人工批准/拒绝、前端回灌、整轮取消、前端超时）都经过这里 —— 排查"这一轮到底
     * 是卡在人身上、还是卡在机器上"只需要按 runId 拉出这些行看 {@code waitedMs} 与 {@code actor}。
     *
     * @param decision 决策类型（{@code approve}/{@code reject}/{@code frontend_result}/{@code cancel}/{@code timeout}）
     * @param outcome  提交结局（{@code ACCEPTED}/{@code DUPLICATE}/{@code NOT_FOUND} …）
     * @param actor    谁拍的板（{@code user}=人；{@code system}=超时等系统动作）
     */
    private void traceDecision(String runId, String toolCallId, String decision, PendingToolCall pending,
                               String outcome, String actor) {
        // waitedMs = 卡送达（req 位）→ 决策；取不到请求时刻时写 none（不写 -1：-1 会被 awk 当成"负数毫秒"）
        Object waitedMs = "none";
        if (pending != null && pending.getResolvedAtMs() > 0 && pending.getReqAtMs() > 0) {
            waitedMs = Math.max(0L, pending.getResolvedAtMs() - pending.getReqAtMs());
        }
        String kind = pending == null ? "none"
                : (PendingToolCall.KIND_FRONTEND.equals(pending.getKind()) ? "frontend" : "confirm");
        // timeoutS：本条目等待上限（none = 无上限）；与 approval_suspend 的同一把尺（suspendWaitSeconds）
        Integer timeoutS = pending == null ? null : suspendWaitSeconds(pending);
        long resolvedAtMs = pending == null ? 0L : pending.getResolvedAtMs();
        // suspendMs = 挂起开始（arm，即 suspended 帧之前）→ 决策；与 waitedMs（单张卡送达 → 决策）区分：
        // 一批多卡时后面的卡 suspendMs 明显更长（它在前几张卡的等待里排过队）
        long suspendStartedAtMs = this.suspensionStartedAtMs.getOrDefault(LocalRunKey.of(runId), 0L);
        // 同一毫秒内决策 = 0ms（用 >= 而不是 >：毫秒粒度下"同一毫秒"是常态，不能因此写成 -1）
        long suspendMs = suspendStartedAtMs > 0L && resolvedAtMs >= suspendStartedAtMs
                ? resolvedAtMs - suspendStartedAtMs : -1L;
        AiTrace.eventOn(runId, sessionOf(runId), "approval_decided", "toolCallId", toolCallId, "decision",
                decision, "actor", actor, "outcome", outcome, "waitedMs", waitedMs, "suspendMs", suspendMs,
                "kind", kind, "timeoutS", timeoutS == null ? "none" : timeoutS,
                "tool", pending == null ? null : pending.getName(),
                "status", pending == null ? null : pending.getStatus());
    }

    /**
     * 决策行的 sessionId：<b>先看当前线程的 MDC</b>（驱动线程/等待线程本来就有），
     * 没有才回查快照 —— 决策路径对时延敏感，不为一行日志多付一次 Redis 读。
     */
    private String sessionOf(String runId) {
        String fromMdc = AiTrace.currentSessionId();
        return ObjectUtils.getIfNull(fromMdc, () -> snapshotSessionId(runId));
    }

    /**
     * <b>写路径</b>读条目：优先 {@link RunStore#pendingRaw}（不做 req/guard 读侧合并）。
     *
     * <p>为什么写路径必须看原始态：{@code pending()} 会把 guard 结论合进返回值 ——
     * 写者刚抢到 guard 就复读时，会看到"已决"（其实是自己刚写的那条 guard），于是把自己判成重复提交；
     * 而 WAL 补齐要判断的也是"存储里还是不是 PENDING"。
     *
     * <p>替身（未实现 {@code pendingRaw} 的 mock）返回 null 时回落 {@code pending()}：
     * 既有用例的桩因此零改动。
     */
    private PendingToolCall pendingForWrite(String runId, String toolCallId) {
        PendingToolCall raw = this.store.pendingRaw(runId, toolCallId);
        return ObjectUtils.getIfNull(raw, () -> this.store.pending(runId, toolCallId));
    }

    /**
     * 入口 kind 校验（入口 kind 校验批）：<b>服务端条目</b>声明的种类是否与本入口要求相符。
     *
     * <ul>
     * <li>条目带 kind 且不符 ⇒ {@code true}（调用方回 {@link Outcome#TOOL_KIND_MISMATCH}，
     *     条目一个字节都不改）；</li>
     * <li><b>{@code kind=null} 也 ⇒ {@code true} + WARN</b>：kind 是服务端写入的通道事实，
     *     缺失时无法证明这个条目该走确认门还是前端回灌。缺证据不授权 —— <b>不得批准、不得执行</b>，
     *     显式回 {@code TOOL_KIND_MISMATCH}，条目保持原状（不再"放行 + WARN"）；</li>
     * <li>相符 ⇒ {@code false}。</li>
     * </ul>
     *
     * <p>位置刻意在 {@code PENDING} 判定<b>之前</b>：错入口是比"重复提交"更根本的事实 ——
     * 一个已决的前端条目被发到 {@code /confirm} 时，报 mismatch 才能让调用方知道该换接口，
     * 报 DUPLICATE 只会让它继续发错。而<b>正确</b> kind 的重复提交照旧 DUPLICATE（幂等口径不变）。
     *
     * @param endpoint 入口名（只进日志，便于定位是谁把哪张卡发错了）
     */
    private boolean isKindMismatch(PendingToolCall pending, String expectedKind, String endpoint) {
        if (!pending.hasKind()) {
            log.warn("entry has no kind; approval/submission refused (no evidence, no authorization) toolCallId={} name={} endpoint={} expected={} (no state write, no guard, no frame)", pending.getToolCallId(), pending.getName(), endpoint,
                    expectedKind);
            return true;
        }
        if (pending.isKind(expectedKind)) {
            return false;
        }
        log.warn("endpoint does not match entry kind toolCallId={} name={} kind={} endpoint={} expected={} (no state write, no guard, no frame)",
                pending.getToolCallId(), pending.getName(), pending.getKind(), endpoint, expectedKind);
        return true;
    }

    /**
     * guard 已被别的写者抢到时的收敛路径（R4 的"恰一次"）：结论已定 ⇒ 按幂等回 {@code DUPLICATE}。
     *
     * <h2>WAL 修复（不补帧，刻意）</h2>
     * guard 有值而条目仍是 {@code PENDING} = 上一写者死在"写 guard → 改条目"之间（{@code ai:decided}
     * 就是那条 WAL）。此时按 guard 的值把条目补齐，让等待侧/续跑侧能收敛出结论。
     *
     * <p><b>这里不发回执帧</b>：抢到 guard 的写者可能只是"还在落库的路上"，本方法无法区分
     * "它死了"与"它正在写" —— 发了就会在正常的双写竞争里出现两帧（R4 锁的正是"帧恰一次"）。
     * 帧的发送权只属于 guard 的持有者；条目补齐后，后果帧（{@code tool_result} 等）照常由驱动方产出。
     */
    private Submission convergeOnDecided(String runId, String toolCallId, String recorded) {
        String decidedStatus = statusOfDecision(recorded);
        // 用"原始"条目：pending() 已经把 guard 结论合进返回值（读侧收敛），
        // 拿合并后的视图判断"要不要补齐"就永远看不到该补的那一态。
        PendingToolCall pending = this.store.pendingRaw(runId, toolCallId);
        if (pending == null) {
            return new Submission(Outcome.NOT_FOUND, null, false, null);
        }
        if (!PendingToolCall.PENDING.equals(pending.getStatus())) {
            return new Submission(Outcome.DUPLICATE, pending, false, null);
        }
        if (decidedStatus == null || !RunStore.isDecisionStatusMergeable(decidedStatus)) {
            // 不可重建的结论（APPROVED / FRONTEND_RESULT）<b>不写裸状态</b> —— 前者需要执行侧字段
            // （executed=false 等由驱动方按 E2 语义补），后者的 resultText 就是用户填的值，裸写会把载荷抹掉。
            // 读侧（RunStore#applyDecisionMarker）对这两类同样不合并 ⇒ 卡继续显示为待处理，不出现"已决但没内容"。
            return new Submission(Outcome.DUPLICATE, pending, false, null);
        }
        // WAL 修复：条目补齐成 guard 记录的结论（执行/发帧都不在这里做）。读侧已据 guard 收敛，
        // 这里的写是<b>持久化</b>同一条结论（否则下次读走别的路径时结论会消失）。
        pending.setStatus(decidedStatus);
        pending.setExecuted(false);
        pending.setResolvedAtMs(System.currentTimeMillis());
        pending.setReason("由另一实例落库的决策（guard=" + decidedStatus + "）；本条为 WAL 补齐");
        if (PendingToolCall.REJECTED.equals(decidedStatus)) {
            pending.setOutcome(ToolOutcome.REJECTED.wire());
            pending.setCode(ToolOutcome.CODE_REJECTED);
            pending.setResultText("用户拒绝了该操作，工具未执行。");
        } else if (PendingToolCall.FRONTEND_CANCELLED.equals(decidedStatus)) {
            pending.setOutcome(ToolOutcome.CANCELLED.wire());
            pending.setCode(ToolOutcome.CODE_FRONTEND_CANCELLED);
        } else if (PendingToolCall.CANCELLED.equals(decidedStatus)) {
            pending.setOutcome(ToolOutcome.CANCELLED.wire());
            pending.setCode(ToolOutcome.CODE_RUN_CANCELLED);
        }
        RunStore.DecisionClaim repair = this.store.tryRepairDecision(runId, pending, recorded);
        if (repair == null) {
            synchronized (submitLockFor(runId)) {
                this.store.putPending(runId, pending);
            }
        } else if (!repair.won()) {
            PendingToolCall current = this.store.pendingRaw(runId, toolCallId);
            return new Submission(current == null ? Outcome.NOT_FOUND : Outcome.DUPLICATE, current, false, null);
        }
        log.warn("decision guard already held by another writer (rejected as idempotent; entry reconciled from WAL, no receipt frame re-sent) runId={} toolCallId={} guard={}",
                runId, toolCallId, recorded);
        // 补出来的结论必须有驱动者 —— 否则这张卡停在"已决 + 没人推进"（尤其确认门没有超时兜底）。
        // 走的就是死卡兜底同一条判定（woke=false：本进程确实没有等待方，否则会走到 WOKE/ACTIVE_LATCH 分支）。
        Submission converged = new Submission(Outcome.DUPLICATE, pending, false, null,
                maybeTriggerResume(runId, false));
        return converged;
    }

    /**
     * guard 原值 {@code <status>|<atMs>|<instanceId>} → status；格式不认识返回 null。
     */
    private static String statusOfDecision(String recorded) {
        if (StringUtils.isBlank(recorded)) {
            return null;
        }
        String status = StringUtils.substringBefore(recorded, '|');
        return status.isBlank() ? null : status;
    }


    /**
     * 前端工具结果回灌的<b>唯一生产入口</b>：显式 {@code outcome} + 可选机器码。
     *
     * <p>表单通过结构化复核并被受理时，缺省 outcome 按真实受理事实记 {@code OK}（含留空）；
     * 其他工具缺失/无法识别仍按 {@link ToolOutcome#UNKNOWN}，显式 UNKNOWN 不改判成功。
     * {@code code} 由前端自报（{@code UI_*} 闭集，入口已归一）。
     */
    public Submission submitFrontendResult(String runId, String toolCallId, String result, String source,
                                           boolean cancelled, String outcome, String code) {
        if (!isConversationVersionCurrent(runId)) {
            return new Submission(Outcome.REJECTED, null, false, null);
        }
        Submission submission = doSubmitFrontendResult(runId, toolCallId, result, source, cancelled, outcome, code);
        traceDecision(runId, toolCallId, cancelled ? "frontend_cancel" : "frontend_result", submission.pending(),
                String.valueOf(submission.outcome()), "user");
        return submission;
    }

    private boolean isFrontendDecisionSignaled(String runId, String toolCallId, PendingToolCall pending,
                                               RunStore.DecisionClaim claim, String resultText) {
        synchronized (submitLockFor(runId)) {
            if (claim == null) {
                this.store.putPending(runId, pending);
            }
            // ===== 决策侧帧册收口（suspend-kill-a 的 FRONTEND_RESULT 残支）=====
            // 前端卡的结局帧由本方法发出、<b>早于</b>续跑 —— 续跑侧再补只会排在 result 之后，
            // 所以补发点必须在这里：同一把 submitLock 内、发结局帧之前。判据是事件日志（跨实例），
            // 原实例的 tool_start 已在归档则一条不补。写出器取 registry.of(runId) 这同一个身份，
            // 保证补发帧与结局帧走同一条取号/落档/订阅扇出路径。
            // 决策幂等不受影响：原子决策已决出唯一写者，重复回灌在上面就返回。
            SseChatEmitter out = this.registry.of(runId);
            try {
                if (out.isToolStartEmittedIfMissing(pending)) {
                    log.info("decision side re-sent missing tool_start runId={} toolCallId={} name={}", runId, toolCallId,
                            pending.getName());
                }
            } catch (RuntimeException ex) {
                // 补发是帧册修复面：失败只 WARN，绝不改变决策语义（落库与唤醒都必须照常完成）
                log.warn("decision side failed to re-send tool_start (decision unaffected) runId={} toolCallId={}", runId, toolCallId, ex);
            }
            out.frontendToolResult(pending, resultText);
            return isSignalDelivered(runId, toolCallId);
        }
    }

    /**
     * 回灌的写入本体（{@link #submitFrontendResult} 去掉结构化留痕的那一层）。
     */
    private Submission doSubmitFrontendResult(String runId, String toolCallId, String result, String source,
                                              boolean cancelled, String outcome, String code) {
        PendingToolCall pending = pendingForWrite(runId, toolCallId);
        if (pending == null) {
            return new Submission(Outcome.NOT_FOUND, null, false, null);
        }
        // 入口 kind 校验（与 submitDecision 同一把尺）：错入口在"取消/复核/写 guard"之前就返回 ——
        // 放弃（cancelled=true）也一样，否则确认门条目会被写成"用户放弃了前端表单"。
        if (isKindMismatch(pending, PendingToolCall.KIND_FRONTEND, "frontend-tool-result")) {
            return new Submission(Outcome.TOOL_KIND_MISMATCH, pending, false, null);
        }
        if (!PendingToolCall.PENDING.equals(pending.getStatus())) {
            return new Submission(Outcome.DUPLICATE, pending, false, null);
        }
        FrontendToolGuard.Verdict verdict = inspectResult(runId, pending, result, outcome, cancelled);
        if (verdict != null && !verdict.accepted()) {
            // 复核不过<b>不落 guard</b>：状态不变、挂起继续等待，用户修正后还能重试
            // （占了 guard 就再也没有"第二次机会"了 —— 一次不合法的提交不该把卡消费掉）。
            log.warn("frontend tool submission rejected by safety gate [contract=frontend tool submission rejected by safety gate] (state unchanged; park keeps waiting) runId={} toolCallId={} name={} code={} issueCodes={}", runId, toolCallId, pending.getName(), verdict.code(), verdict.issues().stream().map(i -> i.code()).toList());
            return new Submission(Outcome.REJECTED, pending, false, verdict);
        }
        if (cancelled) {
            return dismiss(runId, pending, source, result);
        }
        return submitAcceptedFrontendResult(runId, toolCallId, pending, result, source, outcome, code, verdict);
    }

    /**
     * 跨任务请求的未执行结算：仅把仍为 {@code PENDING} 的条目单写者收敛为
     * {@code REJECTED_ARGUMENTS}（outcome=rejected、code=reason=TASK_CONTEXT_MISMATCH、
     * transcriptSegmentRequired=false、executed=false），复用既有落库/唤醒/park 结算/续跑派发骨架；
     * 不发任何用户可见工具帧，其余字段保持不变。
     */
    public Submission settleContextMismatch(String runId, String toolCallId, String expectedKind,
                                            Long originalTaskId, Long currentTaskId) {
        PendingToolCall pending = pendingForWrite(runId, toolCallId);
        if (pending == null) {
            return new Submission(Outcome.NOT_FOUND, null, false, null);
        }
        if (isKindMismatch(pending, expectedKind, "context-mismatch")) {
            return new Submission(Outcome.TOOL_KIND_MISMATCH, pending, false, null);
        }
        if (!PendingToolCall.PENDING.equals(pending.getStatus())) {
            return new Submission(Outcome.DUPLICATE, pending, false, null);
        }
        String text = contextMismatchResultText(originalTaskId, currentTaskId);
        applyContextMismatchSettlement(pending, text);
        markDecisionRecoveryDue(runId);
        RunStore.DecisionClaim claim = this.store.tryApplyDecision(runId, pending);
        if (claim != null && !claim.won()) {
            return convergeOnDecided(runId, toolCallId, claim.recorded());
        }
        boolean woke;
        synchronized (submitLockFor(runId)) {
            if (claim == null) {
                this.store.putPending(runId, pending);
            }
            woke = isSignalDelivered(runId, toolCallId);
        }
        afterDecisionReceipt(runId);
        if (canPublishRequestsAheadOfLoop()) {
            settleParkedToolCall(runId, pending, text);
        }
        log.warn("context mismatch settled as not executed runId={} toolCallId={} name={} originalTaskId={} currentTaskId={} (no user frames)",
                runId, toolCallId, pending.getName(), originalTaskId, currentTaskId);
        return new Submission(Outcome.ACCEPTED, pending, woke, null, maybeTriggerResume(runId, woke));
    }

    private static void applyContextMismatchSettlement(PendingToolCall pending, String text) {
        pending.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
        pending.setOutcome(ToolOutcome.REJECTED.wire());
        pending.setCode(ErrorCodes.TASK_CONTEXT_MISMATCH);
        pending.setReason(ErrorCodes.TASK_CONTEXT_MISMATCH);
        pending.setResultText(text);
        pending.setTranscriptSegmentRequired(false);
        pending.setExecuted(false);
        pending.setExecutedBy(null);
        pending.setResolvedAtMs(System.currentTimeMillis());
    }

    private static String contextMismatchResultText(Long originalTaskId, Long currentTaskId) {
        String original = originalTaskId == null ? "未知任务" : "任务 #" + originalTaskId;
        String current = currentTaskId == null ? "未知任务" : "任务 #" + currentTaskId;
        return "TASK_CONTEXT_MISMATCH：本次调用未执行 —— 当前页面上下文属于" + current
                + "，该调用挂起于" + original
                + "。结果已结算，无需重试，也不要调用任何工具、切换或导航任务、新建会话；本轮直接结束并向用户说明本次操作未执行。";
    }

    private Submission submitAcceptedFrontendResult(String runId, String toolCallId, PendingToolCall pending,
                                                    String result, String source, String outcome, String code,
                                                    FrontendToolGuard.Verdict verdict) {
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        ToolOutcome declared = ToolOutcome.fromWire(outcome);
        // 表单已经通过结构化复核并被本入口受理；空对象与留空提交同样是确定结果。
        // 其它工具及显式 UNKNOWN 仍不得推断成功。
        if (declared == null && verdict != null && verdict.accepted()
                && AiToolNames.GENERATIVE_FORM.equals(pending.getName())) {
            declared = ToolOutcome.OK;
        }
        if (declared == null) {
            declared = ToolOutcome.UNKNOWN;
        }
        pending.setOutcome(declared.wire());
        // 批 A：前端机器码随条目落库（入口已归一；未带 = null）。
        pending.setCode(code);
        pending.setReason("source=" + (StringUtils.defaultIfBlank(source, "http-post")));
        String resultText = StringUtils.defaultString(result);
        pending.setResultText(resultText);
        pending.setResolvedAtMs(System.currentTimeMillis());
        markDecisionRecoveryDue(runId);
        RunStore.DecisionClaim claim = this.store.tryApplyDecision(runId, pending);
        if (claim != null && !claim.won()) {
            return convergeOnDecided(runId, toolCallId, claim.recorded());
        }
        boolean woke = isFrontendDecisionSignaled(runId, toolCallId, pending, claim, resultText);
        afterDecisionReceipt(runId);
        // ===== park 结算：决策写胜者也是候选发点（在提交锁之外）=====
        // ① 不判 woke（那是实例内事实，见 settleParkedToolCall 的方法注）：park 开启时本行与源实例
        //    批循环可能先后都到，由 ai:observed 的首写者仲裁；非 park 时结算权始终在等待线程手上。
        // ② 必须在锁外：提交锁按 run 条带化后不再跨 run 排队，但持锁做 Redis/删盘往返仍会推迟
        //    <b>同一轮</b>的决策可见性（等待侧也读这把锁，见 await）。次序不变：落库 → 结局帧 → 唤醒
        //    之后才发这一行，再往后才是续跑派发（maybeTriggerResume），因此"帧先于 end、end 先于续跑"仍成立。
        if (canPublishRequestsAheadOfLoop()) {
            settleParkedToolCall(runId, pending, resultText);
        }
        // ===== 校验与消费分离（2026-10-29 修复批）=====
        return new Submission(Outcome.ACCEPTED, pending, woke, null, maybeTriggerResume(runId, woke));
    }

    /**
     * 第一个认领该工具名的复核器的回灌判定；没有复核器返回 null（= 该工具不受闸门约束）。
     */
    private FrontendToolGuard.Verdict inspectResult(String runId, PendingToolCall pending, String result,
                                                    String outcome, boolean cancelled) {
        for (FrontendToolGuard guard : this.frontendGuards) {
            if (guard.isSupported(pending.getName())) {
                return guard.inspectResult(runId, pending.getToolCallId(), pending.getName(), pending.getArguments(),
                        result, outcome, cancelled);
            }
        }
        return null;
    }

    /**
     * 用户主动放弃（关闭/取消表单）：与决策写入同一套次序（落库 → 发结局帧 → 唤醒）。
     *
     * <p>为什么要有这个终态：前端工具此前只有"回灌结果"与"超时/整轮取消"出口 ——
     * 用户关掉表单时前端<b>没有合法动作</b>，挂起只能悬到该工具自己的上限（即时执行类前端工具
     * {@code app.ai.hitl.frontend-tool-timeout}；{@code generative_form} 自 2026-10-20 起无上限）。
     * 取消终态把"用户不打算填了"变成一次明确的、立刻的收敛
     * （且与"没人响应"的超时语义分开，排障时看得清）。
     */
    private Submission dismiss(String runId, PendingToolCall pending, String source, String result) {
        pending.setStatus(PendingToolCall.FRONTEND_CANCELLED);
        pending.setOutcome(ToolOutcome.CANCELLED.wire());
        pending.setCode(ToolOutcome.CODE_FRONTEND_CANCELLED);
        pending.setReason("FRONTEND_DISMISSED" + (StringUtils.isBlank(source) ? "" : " source=" + source));
        pending.setExecuted(false);
        pending.setResolvedAtMs(System.currentTimeMillis());
        String text = cancellationText();
        pending.setResultText(text);
        markDecisionRecoveryDue(runId);
        RunStore.DecisionClaim claim = this.store.tryApplyDecision(runId, pending);
        if (claim != null && !claim.won()) {
            return convergeOnDecided(runId, pending.getToolCallId(), claim.recorded());
        }
        boolean woke;
        synchronized (submitLockFor(runId)) {
            if (claim == null) {
                this.store.putPending(runId, pending);
            }
            this.registry.of(runId).frontendToolResult(pending, text);
            woke = isSignalDelivered(runId, pending.getToolCallId());
        }
        afterDecisionReceipt(runId);
        // 与回灌同一口径：锁外发、按 ai:observed 仲裁、次序在结局帧与唤醒之后、续跑派发之前
        if (canPublishRequestsAheadOfLoop()) {
            settleParkedToolCall(runId, pending, text);
        }
        log.info("frontend tool cancelled by user [contract=frontend tool cancelled by user] runId={} toolCallId={} name={}", runId, pending.getToolCallId(), pending.getName());
        return new Submission(Outcome.ACCEPTED, pending, woke, null, maybeTriggerResume(runId, woke));
    }

    private String cancellationText() {
        return "FRONTEND_CANCELLED：用户取消了该前端操作（关闭表单/放弃填写），"
                + "本次调用未获得任何数据；如需继续，请改为向用户询问或换用其它方式。";
    }

    /**
     * <b>park 结算的观测收口</b>：{@code tool_call_end}，恰一次。
     *
     * <h2>为什么发在这里</h2>
     * park 之后"等人/等前端"这件事不再占用线程，工具的结算可能发生在决策落库之后的<b>续跑</b>里
     * （{@code ResumeService} 重建历史 → 该条目走"复用结果"分支）。那条分支是重挂/重试的公共通道，
     * 在它那里记账会被放大成"重挂次数"，故<b>不是</b>发点。真正的发点由
     * {@link com.example.configmgr.ai.observe.SettlementObservationStore} 的首写者仲裁选出：
     * 本类（决策 / 放弃 / 整轮取消 / 前端回执到期收敛的胜者）、{@code SpToolCallingManager}
     * 的内联批循环与 abort 结算、续跑认领胜者共抢
     * {@code ai:observed:<tenantId>:<userId>:<runId>} 的同一 field，抢到者发一行并记一次审计。
     *
     * <p><b>覆盖边界（如实登记）</b>：发点覆盖 <b>已决 / 放弃 / 整轮取消 / 前端回执到期（park 后
     * 的 {@code expireFrontend} 收敛，见 {@link #scheduleParkedFrontendExpiry}）/ 执行认领</b> 五类，
     * 超时与取消不再缺席。仍缺席的只有两条形态：
     * ①{@code convergeOnDecided}（决策 guard 已被别的写者持有）<b>刻意不补</b> —— 发点归 guard 持有者，
     * 胜者若死在"落库 → 结算"之间，该条仍是 0 行；②非 park 且全集群都没有等待方（进程死在等待中、
     * 尚未续跑），那一行仍缺席，与 park 缺陷之前的存量口径一致。
     *
     * <h2>为什么<b>不</b>用 {@code woke} 判发不发</h2>
     * {@code woke} 是<b>本进程</b>有没有等待方，而"这条调用会不会被别处结算"是<b>跨实例</b>事实：
     * <ul>
     * <li>I-1：源实例把整批请求帧前移公布后仍在跑前序后端工具；回灌落到另一个实例
     * （那边 {@code woke=false}）发了一行，源实例随后走到该卡又发一行 ⇒ 两条 end；</li>
     * <li>I-2：整批 {@code arm} 预登记让"先答第二张卡"命中（{@code woke=true}）因而本侧不发；
     * 随后循环在第一张卡处 park，{@code clearWaiterLatches} 把那张<b>已唤醒、尚无人 await</b>
     * 的闸门一并摘掉 ⇒ 该卡永久 0 条 end。</li>
     * </ul>
     * 两条都说明"发不发"必须由<b>持久、跨实例</b>的首写者裁决 —— 即
     * {@code ai:observed:<tenantId>:<userId>:<runId>}（见 {@link SettlementObservationStore}）。
     * 于是本侧与批循环、续跑认领胜者谁先到谁发，其余自动让位；续跑的"复用结果"分支仍不参与。
     *
     * <h2>为什么仍要 {@code park 开启}</h2>
     * 关掉 park 时"等人"始终占着一条线程（即使决策落在别的实例，它也会在下一拍轮询到"已决"
     * 并自己结算）——结算权在等待方，决策侧<b>不参与</b>，这是既有口径。
     * 判据与 {@code SpToolCallingManager} 前移 {@code tool_start} 的那条同源
     * （{@link #canPublishRequestsAheadOfLoop()}）。
     *
     * <p>失败只 WARN：帧册/审计是观测面，不得改变决策语义（决策已落库、结局帧已发）。
     */
    private void settleParkedToolCall(String runId, PendingToolCall pending, String text) {
        try {
            ToolCallEndTrace.emitForSettledEntry(this.settlementObservations, runId, snapshotSessionId(runId), pending,
                    text);
        } catch (RuntimeException ex) {
            log.warn("failed to emit tool_call_end for park settlement (decision unaffected) runId={} toolCallId={}", runId,
                    pending.getToolCallId(), ex);
        }
    }

    /**
     * <b>整轮取消的 park 结算</b>：把本次取消收敛成 {@code CANCELLED} 的
     * {@code CONFIRM}/{@code FRONTEND} 条目逐条补一行 {@code tool_call_end}。
     *
     * <h2>为什么由本类出这个入口（而不是取消侧自己拼一行）</h2>
     * park 开启时没有驱动线程：批循环早在 {@code RunParkedException} 处穿出，取消侧
     * （{@code ResilientChatService#cancelTerminal}）只把条目转 {@code CANCELLED} 并补裁决帧 ——
     * 这条调用的结算行再没有别的发点。结算的<b>载荷与跨实例仲裁</b>只有一份
     * （{@link ToolCallEndTrace} + {@code ai:observed}），取消侧需要的正是这一份；
     * 让它自己构造一遍就是"同一调用两种行"的第二来源。故本类提供入口，取消侧只决定<b>时机</b>。
     *
     * <h2>边界（刻意不动）</h2>
     * <ul>
     * <li><b>只在 park 开启时结算</b>：park 关闭时等待线程还在，它会在下一拍轮询到取消并自行结算
     * （{@code SpToolCallingManager} 的批循环）—— 这里再发就是第二条；</li>
     * <li><b>只结算 CANCELLED 的 {@code CONFIRM}/{@code FRONTEND}</b>：{@code BACKEND} 的结算权
     * 归执行认领（{@code tryClaimExecution}），且它在 {@link ToolCallEndTrace} 里<b>不走仲裁</b>
     * （{@code requiresArbitration=false}）—— 由取消侧补发会变成无条件一条，故必须在入口挡掉；
     * 已终态（回灌/超时/放弃）的条目各有自己的发点，取消不是它们的结论；</li>
     * <li><b>只补结算行</b>：不虚构任何未发生的执行事实。</li>
     * </ul>
     *
     * <p>幂等：重复取消仍会走到这里（条目还是 CANCELLED），{@code ai:observed} 的首写者仲裁让
     * 后来者一条都不发；同一次取消只调用一次本方法，冷装配（无仲裁面）也不会重复。
     *
     * @param cancelledBefore 取消<b>之前</b>抓取的条目清单（{@code cancelTerminal} 在
     *                        {@code cancelPendings} 之前取得）；只有同时出现在当前 CANCELLED 集合里的
     *                        才结算 —— 防止把上一轮已取消的条目再结算一次
     * @return 走到结算口的条目数（观测/断言用；真正发出的行数由仲裁决定，可能更少）
     */
    public int settleCancelledToolCalls(String runId, List<PendingToolCall> cancelledBefore) {
        if (runId == null || CollectionUtils.isEmpty(cancelledBefore)
                || !canPublishRequestsAheadOfLoop()) {
            return 0;
        }
        Map<String, PendingToolCall> cancelled = new LinkedHashMap<>();
        for (PendingToolCall pending : this.store.pendingsLenient(runId)) {
            if (pending != null && pending.getToolCallId() != null
                    && PendingToolCall.CANCELLED.equals(pending.getStatus())) {
                cancelled.put(pending.getToolCallId(), pending);
            }
        }
        int settled = 0;
        for (PendingToolCall before : cancelledBefore) {
            PendingToolCall entry = before == null ? null : cancelled.get(before.getToolCallId());
            if (entry == null || !isSettlesOnPark(entry.getKind())) {
                continue;
            }
            settleParkedToolCall(runId, entry, entry.getResultText());
            settled++;
        }
        return settled;
    }

    /**
     * 挂起后可能被"决策/放弃/取消/认领"在<b>别处</b>结算的两个通道 —— 与
     * {@link ToolCallEndTrace} 的仲裁口径同源（{@code BACKEND} 由执行认领独占，不占观测位）。
     */
    private static boolean isSettlesOnPark(String kind) {
        return PendingToolCall.KIND_CONFIRM.equals(kind) || PendingToolCall.KIND_FRONTEND.equals(kind);
    }

    /**
     * 死卡兜底（T3-6a 第 4 方案）：{@code woke=false} 且该轮快照仍是 {@code SUSPENDED} 时，
     * 触发一次 {@link ResumeService#resume(String)} 把"死卡"收敛为真实续跑。
     *
     * <h2>为什么这条路径上一定安全</h2>
     * {@code StartupResumeRunner} 对 {@code resumeable=false} 的轮<b>只 skip</b>（不落终态、不重建等待循环），
     * {@code ResumeService} 对仍 {@code PENDING} 的外部项返回 {@code PENDING_UNRESOLVED} 也不驱动 ——
     * 于是"快照 SUSPENDED + 已无进程等待"在重启后是一个<b>稳态</b>。而此刻外部输入刚到，
     * 条目已经 {@code APPROVED}/{@code REJECTED}/{@code FRONTEND_RESULT}/{@code FRONTEND_CANCELLED}
     * （都不是 PENDING）。用户拒绝/取消由恢复准入直接终止当前 run；其余已决条目走正常重建路径，
     * 死闸门组合天然消失，不需要任何"活闸门检测"（原 S3-7 方案作废）。
     *
     * <h2>五个前置判据（缺一不触发）</h2>
     * <ol>
     * <li>{@code woke=true} → 本进程的等待方已被唤醒，正常续跑路径已成立（{@code WOKE_IN_PROCESS_GATE}）；</li>
     * <li>{@link #hasActiveLatch(String)} → 本进程仍有该 runId 的活跃等待
     *     （R4③ 的毫秒窗：{@code saveSuspended} 写完、latch 还没登记时同进程 confirm 也会看到
     *     {@code woke=false}）—— 触发会双驱动同一轮（{@code ACTIVE_LATCH_IN_PROCESS}）；</li>
     * <li>快照存在且状态为 {@code SUSPENDED}（{@code SNAPSHOT_NOT_SUSPENDED}）；</li>
     * <li>{@link ResumeService} 可用（无 key 的降级装配下 provider 返回 null，{@code NO_RESUME_SERVICE}）；</li>
     * <li><b>抢到续跑权租约</b>：等价于"全集群没有别的实例在等/在驱动这一轮"。
     *     抢不到 ⇒ 不派发（{@code LEASE_HELD_ELSEWHERE}）+ 排一次延迟重试；
     *     无租约设施（兼容构造/降级装配）⇒ 走原逻辑，不带租约派发。</li>
     * </ol>
     *
     * <p><b>触发点是异步的（A9）</b>：动作交给 {@link #resumeTriggerExecutor}（轻量池，
     * 容量与拒绝策略见 {@code AiProperties.Resume}），HTTP 线程<b>立即返回</b>；
     * 池饱和时抛 {@code RejectedExecutionException}，此处<b>吞掉</b>并回
     * {@code EXECUTOR_SATURATED}（外部输入本身已经落库成功，不该因为"续跑没派出去"而报错）。
     * {@link RunStore#tryClaimExecution} 的原子认领仍是"工具恰好一次"的最终兜底。
     *
     * <p>真实续跑结局由 {@link #runResume} 在执行时打 INFO 日志（ACCEPTED /
     * ALREADY_RUNNING / LEASE_HELD_ELSEWHERE / PENDING_UNRESOLVED / POOL_SATURATED / 异常都留痕）。
     */
    private ResumeTrigger maybeTriggerResume(String runId, boolean woke) {
        return triggerResume(runId, woke, true, null);
    }

    /**
     * 触发判定与派发（{@link #maybeTriggerResume} 与内部重试回调共用）。
     *
     * @param allowRetry 是否开启新的重试周期。<b>外部触发路径 true</b>（决策/放弃/回灌、
     *                   前端回执到期裁决、重挂自愈对账、通知触发 —— 启动扫描不走这里，它直接调
     *                   {@code ResumeService}）：在 per-run 锁内按 run 单飞；当前 Cycle 活跃
     *                   （非 ending、未 exhausted、未 localSettled）时返回 {@code IN_PROGRESS}
     *                   且不替换 Cycle。仅旧 Cycle 已 exhausted/localSettled 的收尾窗口允许替换；
     *                   旧 Cycle 的耗尽收流已开始（ending）时先在锁外等其完成再替换，等待受既有
     *                   {@code app.ai.sse.write-timeout} 预算约束，超时或被中断时不替换注册表、
     *                   不派发新 Cycle，返回 {@code ENDING_IN_PROGRESS}（detail 区分
     *                   timeout/interrupted），旧 Cycle/ending 保持到实际 finally 完成；替换使旧
     *                   lease/dispatch 回调全部失效；<b>内部重试回调 false</b>：不清零、不替换、
     *                   不续命，只按捕获的 Cycle 身份与所有者复核。
     */
    public ResumeTrigger triggerResume(String runId, boolean woke, boolean allowRetry) {
        ResumeTrigger versionRejection = conversationVersionTriggerRejection(runId);
        if (versionRejection != null) {
            return versionRejection;
        }
        return triggerResume(runId, woke, allowRetry, null);
    }

    private ResumeTrigger triggerResume(String runId, boolean woke, boolean allowRetry, RetryCycle expectedCycle) {
        boolean external = allowRetry && expectedCycle == null;
        RetryCycle cycle;
        if (external) {
            ExternalCycleStart start = startExternalCycle(runId);
            if (start.rejection() != null) {
                return start.rejection();
            }
            cycle = start.cycle();
        } else {
            cycle = resolveExistingCycle(runId, expectedCycle);
            if (cycle == null) {
                return ResumeTrigger.skipped("STALE_RETRY_CYCLE", null);
            }
        }
        if (!external) {
            return evaluateTrigger(runId, cycle, woke);
        }
        ResumeTrigger result;
        try {
            result = evaluateTrigger(runId, cycle, woke);
        } catch (RuntimeException ex) {
            result = handleExternalTriggerFailure(cycle, ex);
        } finally {
            if (!cycle.awaitingOutcome) {
                releaseClaim(cycle);
            }
        }
        return result;
    }

    private RetryCycle resolveExistingCycle(String runId, RetryCycle expectedCycle) {
        if (expectedCycle != null) {
            return isCurrentCycle(expectedCycle) ? expectedCycle : null;
        }
        String key = LocalRunKey.of(runId);
        synchronized (submitLockFor(runId)) {
            return this.dispatchRetries.get(key);
        }
    }

    private boolean isCurrentCycle(RetryCycle cycle) {
        synchronized (submitLockFor(cycle.runId)) {
            return this.dispatchRetries.get(cycle.key) == cycle;
        }
    }

    private static final int MAX_DISPATCH_RETRY_CYCLES = 1024;

    private RecoveryChain confirmChainOf(RetryCycle cycle, long dueAtMs) {
        RecoveryChain.ConfirmRetryState state = new RecoveryChain.ConfirmRetryState(cycle.cycleId, cycle.generation,
                cycle.owner.name(), cycle.dispatchAttempts, cycle.leaseAttempts, cycle.lastOutcome, cycle.lastStatus,
                cycle.exhausted, cycle.ending);
        return RecoveryChain.confirmRetry(dueAtMs, cycle.chainAttempt, state)
                .withPayloadRevision(cycle.payloadRevision);
    }

    private void bindClaim(RetryCycle cycle, ClaimToken token, int chainAttempt, long payloadRevision) {
        synchronized (submitLockFor(cycle.runId)) {
            cycle.claimToken = token;
            cycle.chainAttempt = chainAttempt;
            cycle.payloadRevision = payloadRevision;
            cycle.localSettled = false;
            cycle.awaitingOutcome = false;
        }
    }

    private void putDispatchCycle(String key, RetryCycle cycle) {
        synchronized (submitLockFor(cycle.runId)) {
            putDispatchCycleInMap(key, cycle);
        }
    }

    private void putDispatchCycleInMap(String key, RetryCycle cycle) {
        synchronized (this.dispatchRetries) {
            if (!this.dispatchRetries.containsKey(key) && this.dispatchRetries.size() >= MAX_DISPATCH_RETRY_CYCLES) {
                evictDispatchCycleLocked();
            }
            this.dispatchRetries.put(key, cycle);
        }
    }

    /**
     * 调用方必须持有 {@code dispatchRetries} 全局监视器，保证 size 检查、淘汰与 put 原子。
     */
    private void evictDispatchCycleLocked() {
        long now = System.currentTimeMillis();
        RetryCycle oldest = null;
        for (RetryCycle candidate : this.dispatchRetries.values()) {
            if (candidate.ending) {
                continue;
            }
            ClaimToken token = candidate.claimToken;
            boolean removable = candidate.localSettled || token == null || token.claimUntilMs() + 30_000L < now;
            if (removable && (oldest == null || candidate.createdAtMs < oldest.createdAtMs)) {
                oldest = candidate;
            }
        }
        if (oldest != null) {
            this.dispatchRetries.remove(oldest.key, oldest);
            return;
        }
        for (RetryCycle candidate : this.dispatchRetries.values()) {
            if (!candidate.ending && (oldest == null || candidate.createdAtMs < oldest.createdAtMs)) {
                oldest = candidate;
            }
        }
        if (oldest != null) {
            this.dispatchRetries.remove(oldest.key, oldest);
            log.warn("confirm dispatch cycle cache full; evicted oldest cycle runId={} cycleId={} limit={}",
                    oldest.runId, oldest.cycleId, MAX_DISPATCH_RETRY_CYCLES);
            return;
        }
        for (RetryCycle candidate : this.dispatchRetries.values()) {
            if (oldest == null || candidate.createdAtMs < oldest.createdAtMs) {
                oldest = candidate;
            }
        }
        if (oldest != null) {
            this.dispatchRetries.remove(oldest.key, oldest);
            log.warn("confirm dispatch cycle cache full with all cycles ending; evicted oldest ending cycle runId={} cycleId={} limit={}",
                    oldest.runId, oldest.cycleId, MAX_DISPATCH_RETRY_CYCLES);
        }
    }

    private void evictCycleIfCurrent(RetryCycle cycle) {
        synchronized (submitLockFor(cycle.runId)) {
            if (this.dispatchRetries.get(cycle.key) == cycle && !cycle.ending) {
                this.dispatchRetries.remove(cycle.key, cycle);
            }
        }
    }

    private void releaseClaim(RetryCycle cycle) {
        ClaimToken token;
        synchronized (submitLockFor(cycle.runId)) {
            token = cycle.claimToken;
            cycle.claimToken = null;
        }
        if (this.recoveryWorkQueue != null && token != null) {
            this.recoveryWorkQueue.isClaimReleased(token);
        }
    }

    private TransitionOutcome settleComplete(RetryCycle cycle) {
        synchronized (submitLockFor(cycle.runId)) {
            if (cycle.localSettled) {
                return TransitionOutcome.applied(false);
            }
            cycle.localSettled = true;
        }
        TransitionOutcome outcome;
        if (cycle.workContext != null) {
            outcome = cycle.workContext.complete();
        } else if (this.recoveryWorkQueue != null && cycle.claimToken != null) {
            outcome = this.recoveryWorkQueue.complete(cycle.claimToken, RecoveryChain.CONFIRM_CHAIN_KEY,
                    cycle.generation, cycle.payloadRevision);
        } else {
            outcome = TransitionOutcome.applied(false);
        }
        if (!outcome.applied()) {
            log.warn("confirm work complete rejected runId={} cycleId={} generation={} reason={}", cycle.runId,
                    cycle.cycleId, cycle.generation, outcome.reason());
        }
        if (!(cycle.exhausted && !cycle.endingHandled)) {
            evictCycleIfCurrent(cycle);
        }
        return outcome;
    }

    private TransitionOutcome settleHandoff(RetryCycle cycle) {
        synchronized (submitLockFor(cycle.runId)) {
            if (cycle.localSettled) {
                return TransitionOutcome.applied(false);
            }
            cycle.localSettled = true;
        }
        TransitionOutcome outcome;
        if (cycle.workContext != null) {
            outcome = cycle.workContext.handoff();
        } else if (this.recoveryWorkQueue != null && cycle.claimToken != null) {
            outcome = this.recoveryWorkQueue.handoff(cycle.claimToken, RecoveryChain.CONFIRM_CHAIN_KEY,
                    cycle.generation, cycle.payloadRevision);
        } else {
            outcome = TransitionOutcome.applied(false);
        }
        if (!outcome.applied()) {
            log.warn("confirm work handoff rejected runId={} cycleId={} generation={} reason={}", cycle.runId,
                    cycle.cycleId, cycle.generation, outcome.reason());
        }
        evictCycleIfCurrent(cycle);
        return outcome;
    }

    private boolean isRetrySettled(RetryCycle cycle, RecoveryChain updatedChain) {
        synchronized (submitLockFor(cycle.runId)) {
            if (cycle.localSettled) {
                return false;
            }
            cycle.localSettled = true;
        }
        TransitionOutcome outcome;
        if (cycle.workContext != null) {
            outcome = cycle.workContext.retry(updatedChain);
        } else if (this.recoveryWorkQueue != null && cycle.claimToken != null) {
            outcome = this.recoveryWorkQueue.retry(cycle.claimToken, updatedChain);
        } else {
            log.warn("confirm retry scheduling unsupported in light assembly without shared recovery work queue (retry not queued) runId={} cycleId={}",
                    cycle.runId, cycle.cycleId);
            outcome = TransitionOutcome.applied(false);
        }
        if (!outcome.applied()) {
            log.warn("confirm work retry rejected runId={} cycleId={} generation={} reason={}", cycle.runId,
                    cycle.cycleId, cycle.generation, outcome.reason());
        }
        if (!(cycle.exhausted && !cycle.endingHandled)) {
            evictCycleIfCurrent(cycle);
        }
        return outcome.applied();
    }

    private void handleConfirmWork(RecoveryWorkContext context) {
        RecoveryChain chain = context.chain();
        RecoveryChain.ConfirmRetryState state = chain.confirm();
        if (state == null || context.identity() == null) {
            log.warn("confirm work rejected: invalid payload runId={} chainKey={}", context.runId(), chain.chainKey());
            context.complete();
            return;
        }
        RetryCycle cycle = rebuildCycle(context, chain, state);
        try (RunContextScope.Scope ignored = RunContextScope.open(context.identity())) {
            evaluateConfirmWork(cycle, context);
        } finally {
            clearWorkContext(cycle, context);
        }
    }

    private RetryCycle rebuildCycle(RecoveryWorkContext context, RecoveryChain chain,
                                    RecoveryChain.ConfirmRetryState state) {
        String key = LocalRunKey.of(context.identity(), context.runId());
        RetryCycle cycle = new RetryCycle(context.runId(), key, context.identity(), state.cycleId(),
                state.generation());
        cycle.owner = parseOwner(state.owner());
        cycle.dispatchAttempts = state.dispatchAttempts();
        cycle.leaseAttempts = state.leaseAttempts();
        cycle.lastOutcome = state.lastOutcome();
        cycle.lastStatus = state.lastStatus();
        cycle.exhausted = state.exhausted();
        cycle.chainAttempt = chain.attempt();
        cycle.payloadRevision = chain.payloadRevision();
        cycle.claimToken = context.token();
        cycle.workContext = context;
        putDispatchCycle(key, cycle);
        return cycle;
    }

    private static RetryOwner parseOwner(String owner) {
        if (StringUtils.isBlank(owner)) {
            return RetryOwner.NONE;
        }
        try {
            return RetryOwner.valueOf(owner);
        } catch (IllegalArgumentException ex) {
            log.warn("unknown persisted retry owner '{}'; treating as NONE", owner, ex);
            return RetryOwner.NONE;
        }
    }

    private void evaluateConfirmWork(RetryCycle cycle, RecoveryWorkContext context) {
        RetryOwner priorOwner = cycle.owner;
        int leaseAttempt = cycle.leaseAttempts;
        boolean leasePhase = priorOwner == RetryOwner.LEASE;
        RuntimeException failure = null;
        try {
            evaluateTrigger(cycle.runId, cycle, false);
        } catch (RuntimeException ex) {
            failure = ex;
        }
        if (failure != null) {
            handleConfirmWorkFailure(cycle, context, leasePhase, leaseAttempt, failure);
            return;
        }
        if (cycle.awaitingOutcome) {
            context.markAsyncPending();
            return;
        }
        if (context.isSettled()) {
            return;
        }
        if (leasePhase && cycle.owner == RetryOwner.LEASE && !cycle.exhausted) {
            continueLeasePhase(cycle, context, leaseAttempt);
            return;
        }
        log.warn("confirm work evaluation did not settle; completing chain runId={} cycleId={}", cycle.runId,
                cycle.cycleId);
        context.complete();
    }

    private void continueLeasePhase(RetryCycle cycle, RecoveryWorkContext context, int attempt) {
        if (attempt < 6) {
            scheduleLeaseAttempt(cycle.runId, cycle, attempt + 1);
        } else {
            synchronized (submitLockFor(cycle.runId)) {
                if (this.dispatchRetries.get(cycle.key) == cycle) {
                    cycle.owner = RetryOwner.DISPATCH;
                }
            }
            log.info("resume lease retry exhausted; handing off to bounded dispatch recheck runId={} attempts={}",
                    cycle.runId, attempt);
            retryDispatch(cycle.runId, cycle);
        }
        if (!context.isSettled()) {
            log.warn("confirm lease-phase continuation did not settle; completing chain runId={} cycleId={}",
                    cycle.runId, cycle.cycleId);
            context.complete();
        }
    }

    private void handleConfirmWorkFailure(RetryCycle cycle, RecoveryWorkContext context, boolean leasePhase,
                                          int leaseAttempt, RuntimeException failure) {
        log.warn("confirm work evaluation threw runId={} cycleId={} leasePhase={}", cycle.runId, cycle.cycleId,
                leasePhase, failure);
        boolean nextLease = false;
        boolean dispatchRetry = false;
        synchronized (submitLockFor(cycle.runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle) {
                dispatchRetry = false;
            } else if (leasePhase && (cycle.owner == RetryOwner.LEASE || cycle.owner == RetryOwner.NONE)) {
                cycle.owner = RetryOwner.LEASE;
                cycle.lastOutcome = "EXCEPTION";
                if (leaseAttempt < 6) {
                    nextLease = true;
                } else {
                    cycle.owner = RetryOwner.DISPATCH;
                    dispatchRetry = true;
                }
            } else {
                cycle.owner = RetryOwner.DISPATCH;
                cycle.lastOutcome = "EXCEPTION";
                dispatchRetry = true;
            }
        }
        if (nextLease) {
            scheduleLeaseAttempt(cycle.runId, cycle, leaseAttempt + 1);
        } else if (dispatchRetry) {
            retryDispatch(cycle.runId, cycle);
        }
        if (!context.isSettled()) {
            log.warn("confirm work failure handling did not settle; completing chain runId={} cycleId={}",
                    cycle.runId, cycle.cycleId);
            context.complete();
        }
    }

    private void clearWorkContext(RetryCycle cycle, RecoveryWorkContext context) {
        synchronized (submitLockFor(cycle.runId)) {
            if (cycle.workContext == context) {
                cycle.workContext = null;
            }
            if (this.dispatchRetries.get(cycle.key) == cycle && cycle.localSettled && !cycle.awaitingOutcome
                    && !cycle.ending) {
                this.dispatchRetries.remove(cycle.key, cycle);
            }
        }
    }

    private enum EndingWait {

        COMPLETED,

        TIMED_OUT,

        INTERRUPTED

    }

    private record ExternalCycleStart(RetryCycle cycle, ResumeTrigger rejection) {

        private static ExternalCycleStart started(RetryCycle cycle) {
            return new ExternalCycleStart(cycle, null);
        }

        private static ExternalCycleStart rejected(ResumeTrigger rejection) {
            return new ExternalCycleStart(null, rejection);
        }

    }

    private ExternalCycleStart startExternalCycle(String runId) {
        String key = LocalRunKey.of(runId);
        TenantUser identity = RequestContextUtils.currentOrNull();
        RetryCycle cycle;
        while (true) {
            CountDownLatch pendingEnding;
            synchronized (submitLockFor(runId)) {
                RetryCycle existing = this.dispatchRetries.get(key);
                if (existing != null && !existing.ending && !existing.exhausted && !existing.localSettled) {
                    return ExternalCycleStart.rejected(
                            ResumeTrigger.skipped("IN_PROGRESS", "已有续跑派发在处理中"));
                }
                if (existing == null || !existing.ending) {
                    cycle = new RetryCycle(runId, key, identity, java.util.UUID.randomUUID().toString(),
                            this.generationSeq.incrementAndGet());
                    putDispatchCycleInMap(key, cycle);
                    break;
                }
                pendingEnding = existing.endingDone;
            }
            EndingWait wait = awaitEnding(runId, pendingEnding);
            if (wait == EndingWait.TIMED_OUT) {
                return ExternalCycleStart.rejected(
                        ResumeTrigger.skipped("ENDING_IN_PROGRESS", "旧耗尽收流尚未完成（timeout）"));
            }
            if (wait == EndingWait.INTERRUPTED) {
                return ExternalCycleStart.rejected(
                        ResumeTrigger.skipped("ENDING_IN_PROGRESS", "旧耗尽收流尚未完成（interrupted）"));
            }
        }
        if (this.recoveryWorkQueue == null) {
            return ExternalCycleStart.started(cycle);
        }
        ExternalCycleStart queued = offerAndClaimExternalCycle(runId, identity, cycle);
        if (queued.rejection() != null) {
            synchronized (submitLockFor(runId)) {
                this.dispatchRetries.remove(key, cycle);
            }
        }
        return queued;
    }

    private ExternalCycleStart offerAndClaimExternalCycle(String runId, TenantUser identity, RetryCycle cycle) {
        if (identity == null) {
            log.warn("confirm external trigger rejected: no identity for shared work queue runId={}", runId);
            return ExternalCycleStart.rejected(
                    ResumeTrigger.skipped("RECOVERY_QUEUE_REJECTED", "IDENTITY_REQUIRED"));
        }
        ResumeTrigger blocked = validateExternalTriggerSnapshot(runId, identity);
        if (blocked != null) {
            return ExternalCycleStart.rejected(blocked);
        }
        ResumeTrigger offerBlocked = offerConfirmChainAndValidate(runId, identity, cycle);
        if (offerBlocked != null) {
            return ExternalCycleStart.rejected(offerBlocked);
        }
        String owner = this.store.instanceId() + ":confirm-trigger:" + this.claimOwnerSeq.incrementAndGet();
        RunClaimResult claim = this.recoveryWorkQueue.claimRun(identity, runId, owner);
        if (!claim.isClaimed()) {
            return ExternalCycleStart.rejected(ResumeTrigger.skipped("QUEUED", claim.status().name()));
        }
        RecoveryChain confirmChain = null;
        List<RecoveryChain> extras = new ArrayList<>();
        for (RecoveryChain chain : claim.chains()) {
            if (chain.type() == RecoveryChainType.CONFIRM_RETRY && chain.businessGeneration() == cycle.generation) {
                confirmChain = chain;
            } else {
                extras.add(chain);
            }
        }
        if (confirmChain == null) {
            this.recoveryWorkQueue.isClaimReleased(claim.token());
            log.warn("confirm external trigger claim did not contain matching confirm chain runId={} generation={}",
                    runId, cycle.generation);
            return ExternalCycleStart.rejected(ResumeTrigger.skipped("QUEUED", "CONFIRM_CHAIN_MISSING"));
        }
        bindClaim(cycle, claim.token(), confirmChain.attempt(), confirmChain.payloadRevision());
        for (RecoveryChain extra : extras) {
            if (!this.recoveryWorkQueue.isChainHandledInline(claim.token(), extra)) {
                log.warn("confirm external trigger extra chain handler did not settle runId={} chainKey={} type={}",
                        runId, extra.chainKey(), extra.type());
            }
        }
        return ExternalCycleStart.started(cycle);
    }

    private ResumeTrigger offerConfirmChainAndValidate(String runId, TenantUser identity, RetryCycle cycle) {
        RecoveryOfferResult offer = this.recoveryWorkQueue.offerExternalConfirmCycle(identity, runId,
                confirmChainOf(cycle, System.currentTimeMillis()));
        if (offer.status() == RecoveryOfferResult.Status.IN_PROGRESS) {
            log.info("confirm external trigger skipped: confirm work already in progress runId={} detail={}", runId,
                    offer.detail());
            return ResumeTrigger.skipped("IN_PROGRESS", "已有续跑派发在处理中");
        }
        if (!offer.isAccepted()) {
            log.warn("confirm external trigger work offer rejected runId={} status={} detail={}", runId,
                    offer.status(), offer.detail());
            return ResumeTrigger.skipped("RECOVERY_QUEUE_REJECTED", offer.status().name());
        }
        return recheckSnapshotAfterOffer(runId, identity, cycle);
    }

    private ResumeTrigger recheckSnapshotAfterOffer(String runId, TenantUser identity, RetryCycle cycle) {
        ResumeTrigger recheck = validateExternalTriggerSnapshot(runId, identity);
        if (recheck == null) {
            return null;
        }
        if (!"SNAPSHOT_NOT_SUSPENDED".equals(recheck.outcome())) {
            log.warn("confirm external trigger snapshot recheck inconclusive after offer; keeping chain for bounded handler runId={} cycleId={} outcome={}",
                    runId, cycle.cycleId, recheck.outcome());
            return null;
        }
        boolean cancelled = this.recoveryWorkQueue.isChainCancelled(identity, runId,
                RecoveryChain.CONFIRM_CHAIN_KEY, cycle.generation);
        log.info("confirm external trigger snapshot changed after offer; cancelled fresh chain runId={} cycleId={} generation={} detail={} cancelled={}",
                runId, cycle.cycleId, cycle.generation, recheck.detail(), cancelled);
        return recheck;
    }

    private ResumeTrigger validateExternalTriggerSnapshot(String runId, TenantUser identity) {
        RunSnapshot snapshot;
        try (RunContextScope.Scope ignored = RunContextScope.open(identity)) {
            snapshot = this.store.get(runId);
        } catch (RuntimeException ex) {
            log.warn("confirm external trigger snapshot check failed (fail closed) runId={}", runId, ex);
            return ResumeTrigger.skipped("STATE_UNKNOWN", "快照不可确认");
        }
        if (snapshot == null) {
            log.info("confirm external trigger rejected before offer: run missing/deleted runId={}", runId);
            return ResumeTrigger.skipped("SNAPSHOT_NOT_SUSPENDED", "快照不存在");
        }
        if (RunSnapshot.isTerminal(snapshot.getStatus())) {
            log.info("confirm external trigger rejected before offer: run terminal runId={} status={}", runId,
                    snapshot.getStatus());
            return ResumeTrigger.skipped("SNAPSHOT_NOT_SUSPENDED", "快照状态 " + snapshot.getStatus());
        }
        return null;
    }

    private EndingWait awaitEnding(String runId, CountDownLatch endingDone) {
        long timeoutMs = this.properties.getSse().getWriteTimeout().toMillis();
        try {
            if (endingDone.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return EndingWait.COMPLETED;
            }
            log.warn("external resume trigger timed out waiting for previous exhaustion ending runId={} timeoutMs={}",
                    runId, timeoutMs);
            return EndingWait.TIMED_OUT;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("external resume trigger interrupted while waiting for previous exhaustion ending runId={} timeoutMs={}",
                    runId, timeoutMs, ex);
            return EndingWait.INTERRUPTED;
        }
    }

    private ResumeTrigger handleExternalTriggerFailure(RetryCycle cycle, RuntimeException failure) {
        synchronized (submitLockFor(cycle.runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle) {
                return ResumeTrigger.skipped("STALE_RETRY_CYCLE", null);
            }
            cycle.owner = RetryOwner.DISPATCH;
            cycle.lastOutcome = "EXCEPTION";
        }
        log.warn("resume trigger failed; classified as EXCEPTION runId={} failure={}", cycle.runId,
                failure.getClass().getSimpleName(), failure);
        retryDispatch(cycle.runId, cycle);
        return ResumeTrigger.skipped("EXCEPTION", "Resume trigger failed");
    }

    private ResumeTrigger evaluateTrigger(String runId, RetryCycle cycle, boolean woke) {
        if (woke) {
            stopCycle(cycle, "WOKE_IN_PROCESS_GATE");
            return ResumeTrigger.skipped("WOKE_IN_PROCESS_GATE", null);
        }
        if (hasActiveLatch(runId)) {
            if (log.isDebugEnabled()) {
                log.debug("dead-card fallback skipped: this process still has an active wait for the runId runId={}", runId);
            }
            stopCycle(cycle, "ACTIVE_LATCH_IN_PROCESS");
            return ResumeTrigger.skipped("ACTIVE_LATCH_IN_PROCESS", null);
        }
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot == null) {
            return handleSnapshotRecheck(runId, cycle, null, "快照不存在");
        }
        try (RunContextScope.Scope ignored = RunContextScope.open(
                new TenantUser(snapshot.getTenantId(), snapshot.getUserId()), snapshot.getLanguage())) {
            return evaluateTriggerSnapshot(runId, cycle, snapshot);
        }
    }

    private ResumeTrigger evaluateTriggerSnapshot(String runId, RetryCycle cycle, RunSnapshot snapshot) {
        String status = snapshot.getStatus();
        if (RunSnapshot.isTerminal(status)) {
            stopCycleWithStatus(cycle, status, "SNAPSHOT_NOT_SUSPENDED");
            return ResumeTrigger.skipped("SNAPSHOT_NOT_SUSPENDED", "快照状态 " + status);
        }
        if (ObjectUtils.notEqual(RunSnapshot.SUSPENDED, status)) {
            return handleSnapshotRecheck(runId, cycle, status, "快照状态 " + status);
        }
        return dispatchSuspendedSnapshot(runId, cycle, snapshot);
    }

    private ResumeTrigger dispatchSuspendedSnapshot(String runId, RetryCycle cycle, RunSnapshot snapshot) {
        synchronized (submitLockFor(runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle) {
                return ResumeTrigger.skipped("STALE_RETRY_CYCLE", null);
            }
            cycle.lastStatus = RunSnapshot.SUSPENDED;
        }
        if (this.resumeServiceProvider == null || this.resumeTriggerExecutor == null) {
            stopCycle(cycle, "NO_RESUME_SERVICE");
            return ResumeTrigger.skipped("NO_RESUME_SERVICE", "本实例未装配续跑通路");
        }
        if (this.resumeServiceProvider.getIfAvailable() == null) {
            stopCycle(cycle, "NO_RESUME_SERVICE");
            return ResumeTrigger.skipped("NO_RESUME_SERVICE", "续跑服务不可用（无 AI key 的降级装配）");
        }
        LeaseService leases = leases();
        if (leases == null) {
            if (!isTransitionedToDispatch(runId, cycle, null)) {
                return ResumeTrigger.skipped("STALE_RETRY_CYCLE", null);
            }
            return dispatchResume(runId, cycle, snapshot, null, false);
        }
        return acquireLeaseAndDispatch(runId, cycle, snapshot, leases);
    }

    private ResumeTrigger acquireLeaseAndDispatch(String runId, RetryCycle cycle, RunSnapshot snapshot,
                                                  LeaseService leases) {
        String leaseKey = this.store.runLeaseKey(runId);
        LeaseService.AcquireResult acquired = leases.acquireFenced(leaseKey, this.store.fenceKey(runId),
                this.properties.getLease().getTtl(), null);
        if (acquired == null) {
            throw new IllegalStateException("resume lease acquire returned null");
        }
        if (acquired.outcome() == LeaseService.AcquireOutcome.UNAVAILABLE
                || (acquired.outcome() == LeaseService.AcquireOutcome.ACQUIRED && acquired.lease() == null)) {
            return handleLeaseUnavailable(runId, cycle);
        }
        LeaseService.Lease lease = acquired.lease();
        if (lease == null) {
            return handleLeaseHeld(runId, cycle);
        }
        if (!isTransitionedToDispatch(runId, cycle, null)) {
            if (acquired.created()) {
                releaseLeaseQuietly(lease, runId, true);
            }
            return ResumeTrigger.skipped("STALE_RETRY_CYCLE", null);
        }
        return dispatchResume(runId, cycle, snapshot, lease, acquired.created());
    }

    private ResumeTrigger handleLeaseUnavailable(String runId, RetryCycle cycle) {
        log.warn("resume lease unavailable; resume dispatch deferred runId={}", runId);
        if (!isTransitionedToDispatch(runId, cycle, "LEASE_UNAVAILABLE")) {
            return ResumeTrigger.skipped("STALE_RETRY_CYCLE", null);
        }
        retryDispatch(runId, cycle);
        return ResumeTrigger.skipped("LEASE_UNAVAILABLE", "续跑权暂不可确认，将在有界重试中恢复");
    }

    private boolean isTransitionedToDispatch(String runId, RetryCycle cycle, String outcome) {
        synchronized (submitLockFor(runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle) {
                return false;
            }
            cycle.owner = RetryOwner.DISPATCH;
            if (outcome != null) {
                cycle.lastOutcome = outcome;
            }
            return true;
        }
    }

    private ResumeTrigger handleLeaseHeld(String runId, RetryCycle cycle) {
        log.info("dead-card fallback not dispatched outcome=LEASE_HELD_ELSEWHERE (another instance holds the resume lease; the decision is persisted and it will resume) runId={}", runId);
        boolean startLease = false;
        boolean shouldRetryDispatch = false;
        synchronized (submitLockFor(runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle) {
                return ResumeTrigger.skipped("STALE_RETRY_CYCLE", null);
            }
            cycle.lastOutcome = "LEASE_HELD_ELSEWHERE";
            if (cycle.owner == RetryOwner.NONE) {
                cycle.owner = RetryOwner.LEASE;
                startLease = true;
            } else if (cycle.owner == RetryOwner.DISPATCH) {
                shouldRetryDispatch = true;
            }
        }
        if (startLease) {
            scheduleLeaseAttempt(runId, cycle, 1);
        } else if (shouldRetryDispatch) {
            retryDispatch(runId, cycle);
        }
        return ResumeTrigger.skipped("LEASE_HELD_ELSEWHERE", "另一实例持有续跑租约");
    }

    private ResumeTrigger handleSnapshotRecheck(String runId, RetryCycle cycle, String status, String detail) {
        boolean retry;
        boolean complete = false;
        synchronized (submitLockFor(runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle) {
                return ResumeTrigger.skipped("STALE_RETRY_CYCLE", null);
            }
            cycle.lastStatus = status;
            cycle.lastOutcome = "SNAPSHOT_NOT_SUSPENDED";
            if (status != null && RunSnapshot.isTerminal(status)) {
                cycle.owner = RetryOwner.NONE;
                retry = false;
                complete = true;
            } else {
                cycle.owner = RetryOwner.DISPATCH;
                retry = true;
            }
        }
        if (complete) {
            settleComplete(cycle);
        } else if (retry) {
            retryDispatch(runId, cycle);
        }
        return ResumeTrigger.skipped("SNAPSHOT_NOT_SUSPENDED", detail);
    }

    private void stopCycle(RetryCycle cycle, String outcome) {
        synchronized (submitLockFor(cycle.runId)) {
            if (this.dispatchRetries.get(cycle.key) == cycle) {
                cycle.owner = RetryOwner.NONE;
                cycle.lastOutcome = outcome;
            }
        }
        settleComplete(cycle);
    }

    private void stopCycleWithStatus(RetryCycle cycle, String status, String outcome) {
        synchronized (submitLockFor(cycle.runId)) {
            if (this.dispatchRetries.get(cycle.key) == cycle) {
                cycle.owner = RetryOwner.NONE;
                cycle.lastStatus = status;
                cycle.lastOutcome = outcome;
            }
        }
        settleComplete(cycle);
    }

    private boolean isCycleOwner(RetryCycle cycle, RetryOwner owner) {
        synchronized (submitLockFor(cycle.runId)) {
            return this.dispatchRetries.get(cycle.key) == cycle && cycle.owner == owner && !cycle.exhausted;
        }
    }

    /**
     * 把续跑动作交给轻量执行器；池饱和时<b>先还租约</b>再如实回报（A9 口径不变）。
     */
    private ResumeTrigger dispatchResume(String runId, RetryCycle cycle, RunSnapshot snapshot,
                                         LeaseService.Lease lease, boolean fresh) {
        AtomicBoolean dispatchInFlight = new AtomicBoolean(fresh && lease != null);
        if (fresh && lease != null) {
            try {
                markDrivingForDispatch(lease, runId, dispatchInFlight);
            } catch (RuntimeException ex) {
                dispatchInFlight.set(false);
                releaseLeaseQuietly(lease, runId, fresh);
                log.warn("dead-card resume queue renewal registration failed runId={}", runId, ex);
                failDispatch(runId, cycle, "DISPATCH_FAILED");
                return ResumeTrigger.skipped("DISPATCH_FAILED", "Resume dispatch failed");
            }
        }
        synchronized (submitLockFor(runId)) {
            cycle.awaitingOutcome = true;
        }
        try {
            this.resumeTriggerExecutor.execute(() -> runDispatchWorker(runId, cycle, snapshot, lease, fresh,
                    dispatchInFlight));
        } catch (RejectedExecutionException ex) {
            clearAwaitingOutcome(cycle);
            return handleDispatchRejection(runId, cycle, lease, fresh, dispatchInFlight, ex);
        } catch (RuntimeException ex) {
            clearAwaitingOutcome(cycle);
            dispatchInFlight.set(false);
            releaseLeaseQuietly(lease, runId, fresh);
            log.warn("dead-card resume dispatch failed runId={}", runId, ex);
            failDispatch(runId, cycle, "DISPATCH_FAILED");
            return ResumeTrigger.skipped("DISPATCH_FAILED", "Resume dispatch failed");
        }
        log.info("dead-card fallback triggered resume (woke=false and snapshot SUSPENDED; dispatched, HTTP returns immediately) runId={}", runId);
        return ResumeTrigger.dispatched();
    }

    private void clearAwaitingOutcome(RetryCycle cycle) {
        synchronized (submitLockFor(cycle.runId)) {
            cycle.awaitingOutcome = false;
        }
    }

    private ResumeTrigger handleDispatchRejection(String runId, RetryCycle cycle, LeaseService.Lease lease,
                                                  boolean fresh, AtomicBoolean dispatchInFlight,
                                                  RejectedExecutionException ex) {
        dispatchInFlight.set(false);
        releaseLeaseQuietly(lease, runId, fresh);
        log.warn("dead-card resume not dispatched (trigger pool saturated) runId={}", runId, ex);
        failDispatch(runId, cycle, "EXECUTOR_SATURATED");
        return ResumeTrigger.skipped("EXECUTOR_SATURATED", "续跑触发池已饱和，本次未派发");
    }

    private void runDispatchWorker(String runId, RetryCycle cycle, RunSnapshot snapshot, LeaseService.Lease lease,
                                   boolean fresh, AtomicBoolean dispatchInFlight) {
        TenantUser identity = new TenantUser(snapshot.getTenantId(), snapshot.getUserId());
        String language = snapshot.getLanguage();
        try (RunContextScope.Scope ignored = RunContextScope.open(identity, language)) {
            if (!isCycleOwner(cycle, RetryOwner.DISPATCH)) {
                if (log.isDebugEnabled()) {
                    log.debug("stale resume dispatch callback skipped runId={}", runId);
                }
                releaseLeaseQuietly(lease, runId, fresh);
                return;
            }
            runResume(runId, cycle, lease, fresh);
        } catch (RuntimeException ex) {
            releaseLeaseQuietly(lease, runId, fresh);
            throw ex;
        } finally {
            dispatchInFlight.set(false);
            if (Thread.currentThread().isInterrupted() && !cycle.localSettled) {
                log.warn("resume dispatch handler interrupted before handoff; claim/work preserved for claim-expiry takeover runId={} cycleId={} generation={}",
                        runId, cycle.cycleId, cycle.generation);
            } else {
                releaseClaim(cycle);
            }
        }
    }

    private void failDispatch(String runId, RetryCycle cycle, String outcome) {
        boolean current;
        synchronized (submitLockFor(runId)) {
            current = this.dispatchRetries.get(cycle.key) == cycle;
            if (current) {
                cycle.owner = RetryOwner.DISPATCH;
                cycle.lastOutcome = outcome;
            }
        }
        if (current) {
            retryDispatch(runId, cycle);
        }
    }

    /**
     * 该结局是否值得<b>有界重派发</b>：都属于"这一拍没有可确认的驱动者，但既不是终态、
     * 也不是有人接管"。
     *
     * <ul>
     * <li>{@code POOL_SATURATED} / {@code SESSION_BUSY}：驱动权暂时拿不到（续跑池满 / 同会话另一轮在跑）；</li>
     * <li>{@code CANCEL_STATE_UNKNOWN}：死卡兜底续跑的入口复查读不出取消标志。{@code CancellationRegistry}
     *     读失败后进入<b>进程级 5s 退避窗</b>，窗内每一拍都返回 {@code UNKNOWN}（A5：不把"没读 Redis"
     *     伪装成"未取消"）⇒ 续跑 fail-closed 拒绝。窗口自愈，所以"等下一拍"是有意义的；一次失败就永久
     *     搁置，会让已结算的前端工具（{@code FRONTEND_RESULT}）没有物化路径。</li>
     * </ul>
     *
     * <p><b>为什么不需要改延迟</b>：既有节拍 2s→4s→8s…（累计 2s / 6s / 14s…）的第 2 拍（6s）就已越过
     * 那个 5s 窗，所以这里只扩结局集合，不动 {@link #dispatchRetryDelay} 与上限。
     *
     * <p><b>为什么 {@code STATE_UNKNOWN} 不在此列</b>：它看着同义，但产地是 {@code ResumeService}
     * 入口那个 {@code catch (RuntimeException)}，同时包住"待决条目读失败（瞬时）"与"条目 JSON 反序列化
     * 失败（{@code IllegalStateException}，永久数据损坏）"—— 后者重试必然全废，只会刷一串 ERROR 与
     * 无意义续跑。不可确认 ≠ 等一拍就好；也不需要它。
     *
     * <p>不在此列：{@code PROVIDER_GONE}（换模型重跑会让历史说谎）、{@code NOT_FOUND} /
     * {@code ALREADY_DONE} / {@code ALREADY_CANCELLED}（已收尾）、{@code ALREADY_RUNNING} /
     * {@code PENDING_UNRESOLVED}（已有人管）、{@code ACCEPTED}（成功）、
     * {@code STATE_UNKNOWN}（可能是永久性条目损坏）。普通 {@code IN_PROGRESS} 与
     * {@code LEASE_HELD_ELSEWHERE} 由 {@link #retryOutcomeOf} 单独纳入同一 dispatch 所有者。
     */
    private static boolean isRetriableDispatchOutcome(ResumeService.Outcome outcome) {
        return outcome == ResumeService.Outcome.POOL_SATURATED || outcome == ResumeService.Outcome.SESSION_BUSY
                || outcome == ResumeService.Outcome.CANCEL_STATE_UNKNOWN;
    }

    /**
     * 统一 dispatch 有界重试：由当前 Cycle 的 DISPATCH 所有者推进，按指数退避排下一拍。
     *
     * <p>计数按外部触发周期计（{@code app.ai.park.max-dispatch-retries}）；{@code max} 次用尽后
     * Cycle 钉死为 exhausted 并保留到中性降级收流完成（{@link #endUnresolvedStream} 携带最后真实技术结局
     * 与最后已知快照状态），收流 finally 完成后移出有界缓存，本周期内不再排期。外部新触发等待旧收流完成
     * 后替换 Cycle 并重置预算。临时 {@link AiStateUnavailableException} 在重试拍里留在同一预算继续下一拍。
     */
    private void retryDispatch(String runId, RetryCycle cycle) {
        int max = this.properties.getPark().getMaxDispatchRetries();
        if (max <= 0) {
            log.warn("resume dispatch retry disabled (max-dispatch-retries<=0); completing chain runId={}", runId);
            settleComplete(cycle);
            return;
        }
        boolean exhaustedNow = false;
        String lastOutcome = null;
        String lastStatus = null;
        RecoveryChain updated = null;
        int scheduledAttempt = 0;
        Duration delay = null;
        synchronized (submitLockFor(runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle || cycle.owner != RetryOwner.DISPATCH
                    || cycle.exhausted) {
                return;
            }
            int attempt = ++cycle.dispatchAttempts;
            if (attempt > max) {
                cycle.dispatchAttempts = max + 1;
                cycle.exhausted = true;
                if (attempt == max + 1) {
                    exhaustedNow = true;
                    lastOutcome = cycle.lastOutcome;
                    lastStatus = cycle.lastStatus;
                }
            } else {
                delay = dispatchRetryDelay(attempt);
                cycle.chainAttempt++;
                updated = confirmChainOf(cycle, System.currentTimeMillis() + delay.toMillis());
                scheduledAttempt = attempt;
            }
        }
        if (updated != null) {
            boolean settled = isRetrySettled(cycle, updated);
            log.info("resume dispatch failed (pool full / session busy / state unconfirmed); bounded retry {}/{} queued runId={} delayMs={} settled={}",
                    scheduledAttempt, max, runId, delay.toMillis(), settled);
        }
        if (exhaustedNow) {
            settleComplete(cycle);
            releaseClaim(cycle);
            log.error("resume dispatch still failed after {} bounded retries in this trigger cycle (decision persisted; card keeps its last known state and the next explicit interaction/reattach resets the count; startup scan calls ResumeService directly and does not reset this budget) runId={} lastOutcome={} lastStatus={}",
                    max, runId, lastOutcome, lastStatus);
            endUnresolvedStream(runId, cycle, max, lastOutcome, lastStatus);
        }
    }

    /**
     * 预算耗尽的<b>中性降级结局</b>：给仍挂在本轮上的连接发<b>一次</b>可区分的"结局未确认"帧，然后收流。
     *
     * <h2>为什么要发（而不是只收流）</h2>
     * 走到这里的事实是：决策/回灌<b>已落库</b>，但这一轮没有任何可确认的驱动方（取消状态读不出来
     * ⇒ 续跑 fail-closed，或已确认取消却持续 {@code IN_PROGRESS}），有界重派发已经用尽。
     * 连接若只是静静挂着，客户端既拿不到终帧，也拿不到"这一轮为什么停在这里"的任何信号 ——
     * 只能等自己的超时（服务端 emitter 无传输超时）。
     *
     * <h2>为什么不是 done / 不是新的错误体系</h2>
     * <ul>
     * <li><b>不是终态</b>：不发 {@code done}（含 {@code cancelled:true}）、不写快照、不改条目 ——
     *     工具是否执行仍然<b>未知</b>（条目原样：{@code APPROVED} / {@code executed=false} /
     *     {@code outcome=null}）；</li>
     * <li><b>不入归档</b>：只投递给当下挂着的连接（{@link SseChatEmitter#unresolvedEnding}）。
     *     归档里写终帧会把这一轮的帧流判死（回放即收尾、取消收尾跳过 {@code done{cancelled:true}}），
     *     而这一轮其实仍可被显式恢复；</li>
     * <li><b>复用既有词汇</b>：帧语义 = 中性的"未确认"（{@code unconfirmed=true}）。普通耗尽仍用
     *     {@code AI_REDIS_UNAVAILABLE} + {@code reason=CANCEL_STATE_UNKNOWN}；已确认取消的持续
     *     {@code IN_PROGRESS} 耗尽改用 {@code AI_RESUME_FAILED} +
     *     {@code reason=CANCEL_FINALIZE_IN_PROGRESS}，不再把明确取消误报成取消状态未知。</li>
     * </ul>
     *
     * <p><b>一次与线性化</b>：调用方以 {@code attempt == max+1} 标记耗尽并携带捕获的 Cycle 进入本方法；
     * 在 per-run 锁内核对注册表当前 Cycle 后置 {@code ending} 再于锁外投递，外部替换遇到 {@code ending}
     * 必须等待其完成；新 Cycle 先替换则本方法直接跳过，旧收流不再触碰新周期的连接。
     *
     * <p>没有连接时什么都不做（没有要解开的等待，也不留归档痕迹）；下一次重挂/显式恢复会重新拥有
     * 完整预算并重新派发。
     */
    private void endUnresolvedStream(String runId, RetryCycle cycle, int attempts, String lastOutcome,
                                     String lastStatus) {
        CountDownLatch endingDone;
        synchronized (submitLockFor(runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle || cycle.endingHandled) {
                return;
            }
            cycle.endingHandled = true;
            cycle.ending = true;
            endingDone = new CountDownLatch(1);
            cycle.endingDone = endingDone;
        }
        try {
            deliverUnresolvedEnding(runId, attempts, lastOutcome, lastStatus);
        } finally {
            try {
                synchronized (submitLockFor(runId)) {
                    cycle.ending = false;
                    if (this.dispatchRetries.get(cycle.key) == cycle) {
                        this.dispatchRetries.remove(cycle.key, cycle);
                    }
                }
            } finally {
                endingDone.countDown();
            }
        }
    }

    private SseChatEmitter findOrCreateUnresolvedEmitter(String runId) {
        SseChatEmitter out = this.registry.find(runId);
        if (out == null && RequestContextUtils.currentOrNull() != null) {
            try {
                out = this.registry.of(runId);
            } catch (RuntimeException ex) {
                log.warn("dispatch budget exhausted: terminal frame reconcile lookup failed runId={}", runId, ex);
            }
        }
        return out;
    }

    private boolean isDispatchTerminalReconciled(SseChatEmitter out) {
        SseChatEmitter.TerminalReconcileResult reconcile = out.reconcileTerminalFrame("dispatch-budget-exhausted");
        if (reconcile == SseChatEmitter.TerminalReconcileResult.TERMINAL_ARCHIVED) {
            if (out.subscriberCount() > 0) {
                out.deliverArchivedTerminalToSubscribers();
            }
            return true;
        }
        if (reconcile == SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED) {
            return true;
        }
        return out.subscriberCount() == 0;
    }

    private void deliverUnresolvedEnding(String runId, int attempts, String lastOutcome, String lastStatus) {
        SseChatEmitter out = findOrCreateUnresolvedEmitter(runId);
        if (out == null) {
            return;
        }
        try {
            if (isDispatchTerminalReconciled(out)) {
                return;
            }
            if (BooleanUtils.isTrue(out.isTerminalFrameArchived())) {
                // 归档里已有终帧（另一条路径已收尾）：交给它，不补第二帧
                out.completeSubscriptions();
                return;
            }
            String outcome = StringUtils.defaultIfBlank(lastOutcome, "CANCEL_STATE_UNKNOWN");
            String code;
            String reason;
            if ("CANCEL_FINALIZE_IN_PROGRESS".equals(outcome)) {
                code = ErrorCodes.AI_RESUME_FAILED;
                reason = "CANCEL_FINALIZE_IN_PROGRESS";
            } else if ("CANCEL_STATE_UNKNOWN".equals(outcome)) {
                code = ErrorCodes.AI_REDIS_UNAVAILABLE;
                reason = "CANCEL_STATE_UNKNOWN";
            } else {
                code = ErrorCodes.AI_RESUME_FAILED;
                reason = outcome;
            }
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("reason", reason);
            extra.put("unconfirmed", true);
            extra.put("retryable", true);
            extra.put("degraded", true);
            extra.put("recoverable", true);
            if (lastStatus != null) {
                extra.put("status", lastStatus);
            }
            extra.put("attempts", attempts);
            int delivered = out.unresolvedEnding(code, resumeUnresolvedMessage(), extra);
            log.info("resume dispatch budget exhausted: neutral degraded outcome sent to {} connections and streams closed runId={} reason={} status={} (snapshot state not fabricated; explicit resume still possible)",
                    delivered, runId, reason, lastStatus);
        } catch (RuntimeException ex) {
            log.warn("failed to deliver degraded outcome after resume budget exhaustion (stream still closed; no dangling connection) runId={}", runId, ex);
            out.completeSubscriptions();
        }
    }

    /**
     * 预算耗尽时用户面的中性短句（双语各一份；不声称成功/失败/取消，也不新增错误码）。
     */
    private static String resumeUnresolvedMessage() {
        return ReplyLanguage.of(RequestContextUtils.currentLocale()).isEnglish()
                ? "Your decision was recorded, but this turn could not be resumed just now. The outcome is not "
                + "confirmed yet and the turn can still be recovered."
                : "决定已记录，但这一轮此刻未能继续执行；结果尚未确认，本轮仍可恢复。";
    }

    /**
     * 轮终态的进程内清理：只清本 run 的统一 {@link RetryCycle} 注册项（{@link #dispatchRetries}）。
     *
     * <p>结算与耗尽收流路径已在当前项上按有界缓存清理；本方法作为终态兜底幂等清除残留项。边界刻意很窄：
     * 只移除当前身份的注册项，不碰租约（{@code LeaseService} 的 ended 墓碑/epoch）、Redis 帧册、
     * 挂起条目与 {@code latches}；清理只意味着后续外部触发重新拥有完整周期，不会派发、唤醒或发帧。
     * 调用时机由终态收尾方（{@code CancelFinalizer} / 终态写成功之后）决定。
     */
    public void clearRunState(String runId) {
        if (StringUtils.isBlank(runId)) {
            return;
        }
        TenantUser identity = RequestContextUtils.currentOrNull();
        Object removed = null;
        if (identity != null) {
            String key = LocalRunKey.of(identity, runId);
            synchronized (submitLockFor(runId)) {
                removed = ((Map<?, ?>) this.dispatchRetries).remove(key);
            }
        }
        if (this.recoveryWorkQueue == null || identity == null) {
            return;
        }
        if (removed instanceof RetryCycle cycle) {
            this.recoveryWorkQueue.isChainCancelled(identity, runId, RecoveryChain.CONFIRM_CHAIN_KEY,
                    cycle.generation);
        } else {
            this.recoveryWorkQueue.isCurrentChainCancelled(identity, runId, RecoveryChain.CONFIRM_CHAIN_KEY);
        }
        this.recoveryWorkQueue.cancelAllForRun(identity, runId);
    }

    /**
     * 第 {@code attempt} 次重派发的间隔（缺省 2s/30s；算式见 {@link DispatchRetryBackoff}）。
     */
    private Duration dispatchRetryDelay(int attempt) {
        Duration base = this.properties.getPark().getDispatchRetryDelay();
        if (base == null || base.isNegative() || base.isZero()) {
            base = Duration.ofSeconds(2);
        }
        Duration cap = this.properties.getPark().getDispatchRetryMaxDelay();
        if (cap == null || cap.isNegative() || cap.isZero()) {
            cap = Duration.ofSeconds(30);
        }
        return DispatchRetryBackoff.delay(attempt, base, cap);
    }

    /**
     * <b>提交时刻</b>抓取这一轮的身份（随后随定时任务携带）。
     *
     * <p>定时线程没有请求身份，而快照/待决/租约的键由身份拼出 —— "先读快照再建作用域"在定时线程上
     * 读到的是 legacy 键（恒 {@code null}），于是所有定时链对带身份的轮次静默失效。身份必须在
     * <b>还有身份的线程</b>（请求线程 / 驱动线程）上取。
     *
     * <p>取值顺序 = 记录身份优先（{@code store.get} 在当前身份键下读，命中即用记录里的
     * {@code tenantId/userId}）；快照<b>尚未建立</b>时退回提交线程的当前身份（那就是即将创建这条记录的
     * 身份）；快照存在时按记录里的 {@code tenantId/userId} 取得身份（任意 long 值均有效）。
     */
    private TenantUser recordIdentityNow(String runId) {
        TenantUser current = RequestContextUtils.currentOrNull();
        try {
            RunSnapshot snapshot = this.store.get(runId);
            if (snapshot != null) {
                return new TenantUser(snapshot.getTenantId(), snapshot.getUserId());
            }
        } catch (RuntimeException ex) {
            log.warn(
                    "could not read snapshot while capturing turn identity (falling back to submitter thread identity) runId={}",
                    runId, ex);
        }
        return current;
    }

    /**
     * 抢租失败后的一次性延迟重试（{@code app.ai.lease.retry-delay}，默认 35s = TTL + 5s 余量）。
     *
     * <p>救的是"holder 已经死了但它没来得及释放"的场景：TTL 到期后本实例就能接管。
     * holder 还活着时重试同样无害 —— 抢租仍失败，走 {@code allowRetry=false} 的静默分支，
     * 不再排下一次（否则一张死卡会永久占用重试线程）。
     */
    private void scheduleLeaseAttempt(String runId, RetryCycle cycle, int attempt) {
        RecoveryChain updated;
        long delayMs;
        synchronized (submitLockFor(runId)) {
            if (this.dispatchRetries.get(cycle.key) != cycle || cycle.owner != RetryOwner.LEASE) {
                return;
            }
            cycle.leaseAttempts = attempt;
            long delaySeconds = 1L << (attempt - 1);
            delayMs = delaySeconds * 1000L;
            cycle.chainAttempt++;
            updated = confirmChainOf(cycle, System.currentTimeMillis() + delayMs);
        }
        boolean settled = isRetrySettled(cycle, updated);
        log.info("resume lease retry {}/6 queued runId={} delayMs={} settled={}", attempt, runId, delayMs, settled);
    }

    private static boolean isLeaseRearmed(ResumeService.ResumeResult result) {
        return result != null && result.body() != null
                && result.body().get(ResumeService.LEASE_REARMED_KEY) instanceof Boolean rearmed
                && BooleanUtils.isTrue(rearmed);
    }

    /**
     * 触发任务本体：调 {@link ResumeService#resume(String, boolean, LeaseService.Lease)} 并把结局打
     * INFO 日志留痕（A9 的"饱和/结局可见"）。
     *
     * <p><b>租约职责</b>：{@code fresh=true}（本次抢到的）才由这里收尾 —— 结局 {@code ACCEPTED}
     * 交续租调度器（终态由 {@code RunStore.save} 释放）；其余结局按 {@link ResumeService.Outcome#isLeaseReleasable()}
     * 的<b>归还白名单</b>决定（{@code IN_PROGRESS} / {@code LEASE_HELD_ELSEWHERE} 有人正在用这一任 ⇒
     * 不还，其余"确认无人接管"的结局当场还）。{@code fresh=false} 表示租约本来就在本进程手里
     * （等待方/上一次派发），本次不动它。
     */
    private void handleResumeOutcome(String runId, RetryCycle cycle, LeaseService.Lease lease, boolean fresh,
                                     ResumeService.ResumeResult result) {
        if (!isCurrentCycle(cycle)) {
            log.info("stale resume outcome ignored for shared work (cycle replaced or cancelled) runId={} cycleId={} generation={} outcome={}",
                    runId, cycle.cycleId, cycle.generation, result == null ? null : result.outcome());
            try {
                handleOutcomeLease(runId, lease, fresh, result);
            } catch (RuntimeException ex) {
                releaseLeaseQuietly(lease, runId, fresh);
                log.warn("stale resume outcome lease cleanup failed runId={}", runId, ex);
            }
            return;
        }
        String outcomeToRetry = retryOutcomeOf(runId, result);
        try {
            handleOutcomeLease(runId, lease, fresh, result);
        } catch (RuntimeException ex) {
            handleResumeFailure(runId, cycle, lease, fresh, ex, true);
            return;
        }
        if (outcomeToRetry != null) {
            boolean current;
            synchronized (submitLockFor(runId)) {
                current = this.dispatchRetries.get(cycle.key) == cycle
                        && cycle.owner == RetryOwner.DISPATCH;
                if (current) {
                    cycle.lastOutcome = outcomeToRetry;
                }
            }
            if (current) {
                retryDispatch(runId, cycle);
            }
            return;
        }
        if (result != null && result.outcome() == ResumeService.Outcome.ACCEPTED) {
            settleHandoff(cycle);
            return;
        }
        if (result == null) {
            stopCycle(cycle, "NO_OUTCOME");
            return;
        }
        stopCycle(cycle, result.outcome().name());
    }

    private String retryOutcomeOf(String runId, ResumeService.ResumeResult result) {
        if (result == null) {
            return null;
        }
        if (result.outcome() == ResumeService.Outcome.IN_PROGRESS) {
            return isCancelConfirmed(runId) ? "CANCEL_FINALIZE_IN_PROGRESS" : "IN_PROGRESS";
        }
        boolean leaseUnavailable = result.outcome() == ResumeService.Outcome.STATE_UNKNOWN
                && result.body() != null && "LEASE_UNAVAILABLE".equals(result.body().get("reason"));
        if (leaseUnavailable) {
            return "LEASE_UNAVAILABLE";
        }
        if (isRetriableDispatchOutcome(result.outcome())) {
            return result.outcome().name();
        }
        return result.outcome() == ResumeService.Outcome.LEASE_HELD_ELSEWHERE
                ? "LEASE_HELD_ELSEWHERE" : null;
    }

    private void handleOutcomeLease(String runId, LeaseService.Lease lease, boolean fresh,
                                    ResumeService.ResumeResult result) {
        if (lease == null) {
            return;
        }
        if (result != null && result.outcome() == ResumeService.Outcome.ACCEPTED) {
            if (fresh) {
                markDrivingGuarded(lease, runId);
            }
            return;
        }
        if (result != null && result.outcome().isLeaseReleasable() && !isLeaseRearmed(result)) {
            releaseLeaseQuietly(lease, runId, fresh);
            return;
        }
        if (result == null) {
            stopQueuedRenewal(lease, runId, fresh);
            log.warn("dead-card resume returned no outcome (treated as taken over: lease not returned, wait at most the TTL) runId={}", runId);
            return;
        }
        if (result.outcome() != ResumeService.Outcome.IN_PROGRESS) {
            stopQueuedRenewal(lease, runId, fresh);
        }
    }

    /**
     * 停止本 dispatch 在入池前登记的续租，不释放租约：让未交棒的 fresh 租约按 TTL 自然过期。
     */
    private void stopQueuedRenewal(LeaseService.Lease lease, String runId, boolean fresh) {
        if (!fresh || lease == null) {
            return;
        }
        LeaseService leases = leases();
        if (leases == null) {
            return;
        }
        try {
            leases.stopDriving(lease);
        } catch (RuntimeException ex) {
            log.warn(
                    "dispatch path failed to stop resume lease renewal runId={} epoch={}", runId, lease.epoch(), ex);
        }
    }

    private void runResume(String runId, RetryCycle cycle, LeaseService.Lease lease, boolean fresh) {
        try {
            ResumeService service = this.resumeServiceProvider.getIfAvailable();
            if (service == null) {
                log.info("dead-card resume outcome runId={} outcome=NO_RESUME_SERVICE", runId);
                releaseLeaseQuietly(lease, runId, fresh);
                stopCycle(cycle, "NO_RESUME_SERVICE");
                return;
            }
            if (hasActiveLatch(runId)) {
                abandonResumeForActiveLatch(runId, cycle);
                return;
            }
            ResumeService.ResumeResult result = invokeResume(service, runId, lease);
            log.info("dead-card resume outcome runId={} outcome={} body={}", runId,
                    result == null ? null : result.outcome(), result == null ? null : result.body());
            handleResumeOutcome(runId, cycle, lease, fresh, result);
        } catch (RunParkedException parked) {
            log.info("dead-card resume parked runId={} toolCallId={} kind={} outcome=PARKED",
                    runId, parked.toolCallId(), parked.kind());
            stopCycle(cycle, "PARKED");
            return;
        } catch (AiStateUnavailableException ex) {
            if (Thread.currentThread().isInterrupted()) {
                log.warn("resume dispatch interrupted while awaiting state (work preserved for takeover) runId={}",
                        runId, ex);
                return;
            }
            handleResumeFailure(runId, cycle, lease, fresh, ex, false);
        } catch (Exception ex) {
            if (Thread.currentThread().isInterrupted()) {
                log.warn("resume dispatch interrupted before handoff (work preserved for claim-expiry takeover) runId={}",
                        runId, ex);
                return;
            }
            handleResumeFailure(runId, cycle, lease, fresh, ex, true);
        }
    }

    private ResumeService.ResumeResult invokeResume(ResumeService service, String runId, LeaseService.Lease lease) {
        AiTrace.markResumeReason(ResumeService.RESUME_REATTACH);
        try {
            return lease == null ? service.resume(runId) : service.resume(runId, false, lease);
        } finally {
            AiTrace.clearResumeReason();
        }
    }

    private void abandonResumeForActiveLatch(String runId, RetryCycle cycle) {
        if (this.cancelFinalizer != null && isCancelConfirmed(runId)) {
            try {
                boolean handedOff = this.cancelFinalizer.isHandedOff(runId, "CANCEL_RESUME_ACTIVE_LATCH");
                log.info("cancel resume handed off after active-latch recheck runId={} handedOff={}", runId, handedOff);
            } catch (RuntimeException ex) {
                log.warn("cancel resume hand-off failed after active-latch recheck runId={}", runId, ex);
            }
        }
        log.info("dead-card resume abandoned runId={} outcome=ACTIVE_LATCH_IN_PROCESS (recheck found an active wait in this process; lease left to the waiter, not returned)", runId);
        stopCycle(cycle, "ACTIVE_LATCH_IN_PROCESS");
    }

    private void handleResumeFailure(String runId, RetryCycle cycle, LeaseService.Lease lease, boolean fresh,
                                     Exception failure, boolean classifyException) {
        if (classifyException) {
            log.error("dead-card resume threw runId={} outcome=EXCEPTION", runId, failure);
        } else {
            log.warn("dead-card resume hit a transient state read failure (scheduled for the next tick of this cycle) runId={}",
                    runId, failure);
        }
        releaseLeaseQuietly(lease, runId, fresh);
        boolean current;
        synchronized (submitLockFor(runId)) {
            current = this.dispatchRetries.get(cycle.key) == cycle
                    && cycle.owner == RetryOwner.DISPATCH;
            if (current && classifyException) {
                cycle.lastOutcome = "EXCEPTION";
            }
        }
        if (current) {
            retryDispatch(runId, cycle);
        }
    }

    /**
     * 只有权威旗标明确为 CANCELLED 才启用取消补偿；UNKNOWN/读失败均保持普通续跑语义。
     */
    private boolean isCancelConfirmed(String runId) {
        try {
            return this.cancellations.cancelState(runId) == CancellationRegistry.CancelState.CANCELLED;
        } catch (RuntimeException ex) {
            log.warn(
                    "cancel state unreadable during resume compensation runId={}", runId, ex);
            return false;
        }
    }

    /**
     * 还没交棒时归还租约（{@code fresh=false} = 租约不归本次调用管，不动它）。
     */
    private void releaseLeaseQuietly(LeaseService.Lease lease, String runId, boolean fresh) {
        if (lease == null || !fresh) {
            return;
        }
        LeaseService leases = leases();
        if (leases == null) {
            return;
        }
        boolean released = false;
        RuntimeException failure = null;
        try {
            released = leases.isReleased(lease);
        } catch (RuntimeException ex) {
            failure = ex;
        }
        if (!released) {
            // 释放未确认时 held 视图可能仍在，续租判据会持续为真；必须显式停本 epoch 的续租，
            // Redis 键按 TTL 收敛，不能靠 supplier 转假（renewTick false 会直接 release）。
            leases.stopDriving(lease);
            if (failure != null) {
                log.warn("dispatch path resume lease release not confirmed (renewal stopped; wait TTL) runId={} epoch={}",
                        runId, lease.epoch(), failure);
            } else {
                log.warn("dispatch path resume lease release not confirmed (renewal stopped; wait TTL) runId={} epoch={}",
                        runId, lease.epoch());
            }
        }
    }

    /**
     * 本进程是否有该 runId 的活跃等待闸门（T3-6a / A8；只读、不加锁外状态、不改 {@code latches} 语义）。
     *
     * <p>判据是<b>前缀</b>而不是 toolCallId：一次挂起可能有多个工具调用（多闸门），
     * 且"防双驱动"关心的是"这一轮还有人在等"，与具体是哪个 toolCallId 无关。
     */
    public boolean hasActiveLatch(String runId) {
        if (runId == null) {
            return false;
        }
        String prefix = latchPrefix(runId);
        for (String key : this.latches.keySet()) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 唤醒本进程内正在等待该 toolCallId 的闸门；无等待方返回 false（不报错）。
     */
    public boolean isSignalDelivered(String runId, String toolCallId) {
        Latch latch = this.latches.get(key(runId, toolCallId));
        if (latch == null) {
            return false;
        }
        latch.signal();
        return true;
    }

    /**
     * <b>park 批</b>：人工等待 park 之后本进程没有等待方，主动 stop / 运维催办必须能推动收敛。
     *
     * <p>走的就是死卡兜底同一条判定（{@code woke=false}）：快照仍 SUSPENDED 才派发续跑；
     * 续跑侧会先看到取消标志（{@code ResumeService} 的早退分支）把快照收敛成
     * {@code CANCELLED} 并取消未决条目 —— 于是"停"不必等下一次用户交互才生效。
     *
     * <p>幂等/安全：没有可派发对象（非 SUSPENDED / 无续跑服务 / 租约在别处）时只返回 skipped，
     * 不改任何状态。
     */
    public ResumeTrigger triggerResumeForParked(String runId) {
        ResumeTrigger versionRejection = conversationVersionTriggerRejection(runId);
        if (versionRejection != null) {
            return versionRejection;
        }
        return triggerResume(runId, false, true, null);
    }

    /**
     * 供诊断/取证：当前进程内有几个挂起闸门。
     */
    public int pendingGates() {
        return this.latches.size();
    }

    /**
     * 闸门键 = <b>身份 + runId + toolCallId</b>（{@link LocalRunKey}）。
     *
     * <p>三段都用 {@code |} 分隔：前缀扫描（{@link #hasActiveLatch} / {@code clearWaiterLatches}）
     * 只看"身份 + runId"，与具体哪张卡无关；身份段在前，别的身份的同名轮次永远不会命中本前缀。
     */
    private static String key(String runId, String toolCallId) {
        return latchPrefix(runId) + toolCallId;
    }

    /**
     * 闸门键的前缀（身份 + runId + 分隔符）：同身份同名轮次的多张卡共享它。
     */
    private static String latchPrefix(String runId) {
        return LocalRunKey.of(runId) + "|";
    }

    /**
     * 进程内闸门：只做唤醒，不承载状态。
     */
    private static final class Latch {

        private final CountDownLatch latch = new CountDownLatch(1);

        boolean isSignaledAfterAwait(long millis) throws InterruptedException {
            return this.latch.await(millis, TimeUnit.MILLISECONDS);
        }

        void signal() {
            this.latch.countDown();
        }

    }

}
