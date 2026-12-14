package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.observe.AiTrace;
import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.CancelledRunFinalizer;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimRequest;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.DispatchRetryBackoff;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RunIds;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.LocalRunKey;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 确认门状态机（S4.2 §2 {@code gate/ConfirmGate}）：放行 / 拒绝（原因回填）。
 *
 * <h2>结局</h2>
 * <ul>
 * <li><b>放行</b>：{@code POST /api/ai/confirm {approved:true}} → Redis 里
 * {@code status=APPROVED, executed=false} → 唤醒循环内的等待 → 由循环执行工具并记台账；</li>
 * <li><b>拒绝</b>：{@code status=REJECTED}，保留"用户拒绝 + 原因"作为决策事实，<b>不执行</b>；
 * 管理器结果边界以 CANCELLED 终止当前 run，拒绝文本不交给官方模型循环；</li>
 * <li><b>取消</b>：整轮被取消（{@code ai:cancel:{c:<escaped-cid>}:<runId>}）→ {@code status=CANCELLED}，不执行。</li>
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
 * 决策状态一律先写 Redis（{@link RunStore}），进程内不再持有唤醒闸门 —— 未决等待始终 park。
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
 * {@link RunStore#claimExecution}：认领发生在执行<b>之前</b>且原子，从而消除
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
 * <h2>续跑权 fencing（B23L1 批②b）</h2>
 * 多实例下"谁在等这张卡 / 谁能推进这一轮"必须有<b>跨进程</b>的答案，进程内不保存等待状态。
 * 与提交锁（{@link #submitLockFor(String)} 的 run 条带）都只是实例内事实。两条接线的落点：
 * <ul>
 * <li><b>等待方持租</b>（{@link #await}）：进入挂起等待即抢 {@code ai:lease:run:{c:<escaped-cid>}:<runId>}，
 * 心跳按 {@code lease.renew-interval} 续租；决策到达时<b>交棒不释放</b>（原循环接手驱动），
 * 取消/中断/前端超时等"本轮不驱动"的出口才释放（epoch scoped，错 epoch 不删别人的租约）；</li>
 * <li><b>触发方抢租</b>：死卡兜底派发前先抢同一把租约，抢不到就不派发并排队重试；
 * 抢不到就<b>不派发</b>（{@code LEASE_HELD_ELSEWHERE}）+ 排一次延迟重试 —— 决策本身早已落库，
 * "续跑没派出去"不是请求失败；</li>
 * <li><b>决策 guard</b>（{@code ai:decided:} 的 {@code HSETNX}）：两个实例并发提交同一张卡时
 * 恰一个 {@code ACCEPTED}、恰一个 {@code DUPLICATE}、回执帧恰一次。</li>
 * </ul>
 * 无租约设施（轻装配/单测、无 Redis 的降级装配）时退回进程内互斥 + 原死卡兜底。
 */
@Slf4j
@Component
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
     * B3d-g2：结算胜者的唯一 continuation 入口。字段注入保持既有构造器与用例签名不变。
     */
    @Autowired(required = false)
    private RecoveryCoordinator recoveryCoordinator;

    /**
     * 会话单飞 claim（B3d claim gate 旁路修复）：前端结果与 dismiss 的决策写必须在真实 claim
     * 之下完成。缺失（未装配）时失败关闭 —— 不得退化成 lease-only 写口。
     */
    private ClaimCoordinator claimCoordinator;

    /**
     * 可选注入会话 claim。字段注入保持既有构造器与用例签名不变；生产上下文由
     * {@code ConversationFactConfig} 提供的 {@link ClaimCoordinator} Bean 注入。
     */
    @Autowired(required = false)
    public void setClaimCoordinator(ClaimCoordinator claimCoordinator) {
        this.claimCoordinator = claimCoordinator;
    }

    /**
     * 续跑触发的<b>轻量执行器</b>（T3-6a / A9）。
     *
     * <p>为什么不能用 {@code suspendExecutor}：{@code RecoveryCoordinator#execute} 内部
     * <b>还会再向 suspendExecutor 提交一次</b>（真正的驱动任务），在 suspendExecutor 的线程里
     * 再提交一次 = 嵌套占用，挂起池容量被同一次续跑吃掉两条线程，饱和时自锁。
     * 故触发动作由本执行器（短任务：一次 Redis 读 + 重建 + 转投）承载，HTTP 线程立即返回。
     */
    private final Executor resumeTriggerExecutor;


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
        int hash = Objects.hashCode(runId);
        return this.submitLocks[(hash & 0x7FFFFFFF) % SUBMIT_LOCK_STRIPES];
    }

    /**
     * 派发失败的<b>有界</b>重试计数（park 批，按 runId，<b>按外部触发周期</b>）。
     *
     * <p>为什么需要：park 之后"推进这一轮"的责任在派发方。续跑池饱和（{@code POOL_SATURATED}）、
     * 会话门被另一轮占着（{@code SESSION_BUSY}）或取消状态此刻不可确认（{@code CANCEL_STATE_UNKNOWN}）
     * 时，如果只记一条日志，用户已经批准的卡会停在"已决 + 无人执行"（W-21 就是后者：已结算的前端
     * 工具没有物化路径）。这里按 {@code app.ai.park.max-dispatch-retries} 有界重派发。
     *
     * <h2>生命周期（按 retryKey 精确清理）</h2>
     * <ul>
     * <li><b>共享</b>：同一外部触发周期内的续派共用同一计数，保证最多 3 次（含首次）；</li>
     * <li><b>耗尽/调度失败</b>：按 {@code retryKey + attempts} 精确 {@code remove}，不把计数永久留在 Map；
     *     新的外部结算触发经 {@code computeIfAbsent} 得到一份全新的 3 次预算；</li>
     * <li><b>终态</b>：{@link #clearRunState(String)} 只清<b>当前身份</b>下本 run 的计数；并发替换后的新计数不会被
     *     旧周期按值删除（{@code remove(key, value)} 的语义）。</li>
     * </ul>
     *
     * <p><b>键 = 身份 + runId</b>（{@link LocalRunKey}）：A 的重派发失败次数不得吃光 B 的同名轮次预算。
     */
    private final Map<String, AtomicInteger> dispatchRetries = new ConcurrentHashMap<>();

    /**
     * RUNNING 期间到达的 continuation 触发：保留到当前驱动 cleanup 后按最新权威状态排空。
     * 键 = 身份 + runId；值保存最新触发（conversationId/identity/cause）；
     * {@code dispatchId} 非空表示 UNKNOWN 收尾必须由该原 dispatch 进入补写路径。
     */
    private final Map<String, PendingContinuation> pendingContinuations = new ConcurrentHashMap<>();

    private record PendingContinuation(String conversationId, TenantUser identity,
                                       RecoveryCoordinator.ContinuationCause cause, String lastOutcome,
                                       String dispatchId) {
    }

    /**
     * 已受理、等待真实驱动完成回调的 continuation；DISPATCHED 后只保留它，不记 settled。
     */
    private final Map<String, InflightContinuation> inflightContinuations = new ConcurrentHashMap<>();

    private record InflightContinuation(String conversationId, String runId, TenantUser identity,
                                        RecoveryCoordinator.ContinuationCause cause, String dispatchId,
                                        AtomicInteger attempts) {
    }

    /**
     * 每个 retryKey 最近一次成功安装的 dispatchId（inflight 移除后仍保留到代次收口）。
     *
     * <p>定时重试与迟到回调在执行前核验"仍是这个代次"；外部新 dispatch 一旦安装就更新此值，
     * 旧代次的定时任务/回调因此直接失效，不得再写 pending 或删除新代次预算。
     */
    private final Map<String, String> latestDispatchIds = new ConcurrentHashMap<>();

    private static final int MAX_CONTINUATION_ATTEMPTS = 3;

    /**
     * 续跑权租约设施。<b>可为 null</b>：轻装配/单测构造器不注入它 —— 此时走"无租约降级"：
     * 派发不带租约、由 {@code RecoveryCoordinator} 的会话 claim 与进程内互斥兜底
     * （单实例仍然正确；跨实例由批②a 的 {@code RunStore} fence 写与认领兜底）。
     *
     * <p>与 {@code RunStore} 注入的是<b>同一个 bean</b>：fence 写（{@code RunStore#save}）读
     * {@code heldRunEpoch} 与本类抢/续/放操作的是同一份进程内视图。
     */
    private final LeaseService leaseService;

    /**
     * 租约、续跑与前端到期任务的一次性延迟调度器（见 {@link RetryScheduler}）。
     */
    private final RetryScheduler retryScheduler;

    /**
     * 默认重试调度器：生产为容器共享 Bean，轻量装配为实例自管回退池。
     */
    private final ScheduledExecutorService retryExecutor;

    private final boolean ownsRetryExecutor;

    /**
     * 释放只做一次（{@code @PreDestroy} 幂等）。
     */
    private boolean retryExecutorShutdown;

    /**
     * 租约、续跑与前端到期任务的<b>一次性</b>延迟调度缝（默认 = 受管单线程调度器）。
     *
     * <p>为什么是接口：用例要断言"35s 后重试一次、holder 还活着就不动作、且不再排下一次"，
     * 真线程只能 sleep 真实时间（慢且不稳）。生产路径就是 {@code schedule(task, 35s)}。
     */
    interface RetryScheduler {

        AutoCloseable schedule(Runnable task, Duration delay);

    }

    /**
     * 停机时有界等待在飞重试任务收尾的时间；超时即 {@code shutdownNow()}。
     */
    private static final long RETRY_SHUTDOWN_WAIT_MS = 1_000L;

    private static RetryScheduler defaultRetryScheduler(ScheduledExecutorService executor) {
        return (task, delay) -> {
            long millis = delay == null ? 0L : Math.max(1L, delay.toMillis());
            var future = executor.schedule(task, millis, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        };
    }

    /**
     * 轻装配构造（6 参：单测等无续跑通路场景）：无续跑通路、无租约设施。
     */
    public ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties,
                       CancellationRegistry cancellations, ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards) {
        this(store, registry, properties, cancellations, beacon, frontendGuards, null, null,
                (RetryScheduler) null);
    }

    /**
     * 轻装配构造（8 参）：有续跑通路、<b>无</b>租约设施 ⇒ 无租约降级
     * （派发走 {@link #continueViaRecovery} → {@code RecoveryCoordinator#executeContinuation}，
     * 由协调器的会话 claim/写门兜底）。
     */
    public ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties,
                       CancellationRegistry cancellations, ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards,
                       @Qualifier("aiResumeTrigger") Executor resumeTriggerExecutor) {
        this(store, registry, properties, cancellations, beacon, frontendGuards,
                resumeTriggerExecutor, null, (RetryScheduler) null);
    }

    public ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties,
                       CancellationRegistry cancellations, ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards,
                       @Qualifier("aiResumeTrigger") Executor resumeTriggerExecutor, LeaseService leaseService) {
        this(store, registry, properties, cancellations, beacon, frontendGuards,
                resumeTriggerExecutor, leaseService, null, null);
    }

    @Autowired
    public ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties,
                       CancellationRegistry cancellations, ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards,
                       @Qualifier("aiResumeTrigger") Executor resumeTriggerExecutor, LeaseService leaseService,
                       @Qualifier("aiResumeLeaseRetryScheduler") ScheduledExecutorService retryExecutor) {
        this(store, registry, properties, cancellations, beacon, frontendGuards,
                resumeTriggerExecutor, leaseService, null, retryExecutor);
    }

    /**
     * 包内构造（测试注入重试调度器）：全部字段的唯一赋值点。
     */
    ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties, CancellationRegistry cancellations,
                ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards,
                Executor resumeTriggerExecutor, LeaseService leaseService, RetryScheduler retryScheduler) {
        this(store, registry, properties, cancellations, beacon, frontendGuards,
                resumeTriggerExecutor, leaseService, retryScheduler, null);
    }

    private ConfirmGate(RunStore store, RunRegistry registry, AiProperties properties, CancellationRegistry cancellations,
                        ToolActivityBeacon beacon, List<FrontendToolGuard> frontendGuards,
                        Executor resumeTriggerExecutor, LeaseService leaseService, RetryScheduler retryScheduler,
                        ScheduledExecutorService retryExecutor) {
        this.store = store;
        this.registry = registry;
        this.properties = properties;
        this.cancellations = cancellations;
        this.beacon = beacon;
        this.frontendGuards = List.copyOf(CollectionUtils.emptyIfNull(frontendGuards));
        this.resumeTriggerExecutor = resumeTriggerExecutor;
        this.leaseService = leaseService;
        ScheduledExecutorService effectiveExecutor = retryExecutor;
        boolean ownsExecutor = false;
        if (retryScheduler == null && effectiveExecutor == null) {
            ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, Executors.defaultThreadFactory());
            pool.setKeepAliveTime(60L, TimeUnit.SECONDS);
            pool.allowCoreThreadTimeOut(true);
            pool.setRemoveOnCancelPolicy(true);
            pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
            effectiveExecutor = pool;
            ownsExecutor = true;
        }
        this.retryExecutor = effectiveExecutor;
        this.ownsRetryExecutor = ownsExecutor;
        this.retryScheduler = retryScheduler == null ? defaultRetryScheduler(effectiveExecutor) : retryScheduler;
        for (int i = 0; i < SUBMIT_LOCK_STRIPES; i++) {
            this.submitLocks[i] = new Object();
        }
    }

    @PreDestroy
    void shutdown() {
        if (this.retryExecutorShutdown) {
            return;
        }
        this.retryExecutorShutdown = true;
        if (!this.ownsRetryExecutor) {
            return;
        }
        this.retryExecutor.shutdown();
        try {
            if (!this.retryExecutor.awaitTermination(RETRY_SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS)) {
                this.retryExecutor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            log.warn("interrupted while awaiting the retry executor shutdown; forcing shutdownNow", ex);
            this.retryExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private ExportFilterDraftStore exportFilterDraftStore;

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
     * "这一轮没人管"（主 CI run 40211303032 · W-30）。
     */
    private CancelledRunFinalizer cancelFinalizer;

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
     * 轮快照的 sessionId（追踪及用户读侧续期用；快照缺失返回 null，调用方据此跳过续期）。
     */
    private String snapshotSessionId(String runId) {
        try {
            RunSnapshot snapshot = this.store.get(runId);
            return snapshot == null ? null : snapshot.getSessionId();
        } catch (Exception ex) {
            if (LogSampling.canAcquire("confirm-snapshot-session-read")) {
                log.warn("could not read sessionId from run snapshot runId={}", runId, ex);
            }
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
        if (pending == null || !Strings.CS.equals(PendingToolCall.KIND_FRONTEND, pending.getKind())) {
            return null;
        }
        if (HUMAN_WAIT_FRONTEND_TOOLS.contains(pending.getName())) {
            return null;
        }
        return frontendToolTimeoutSeconds();
    }

    // ── 等待侧（在官方循环内阻塞） ──────────────────────────────────────────

    /**
     * 未决 await 始终 park，本批请求帧始终前移公布。保留此方法作为帧序单一事实源。
     */
    public boolean canPublishRequestsAheadOfLoop() {
        return true;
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
            boolean confirm = Strings.CS.equals(PendingToolCall.KIND_CONFIRM, pending.getKind());
            if (!confirm && !Strings.CS.equals(PendingToolCall.KIND_FRONTEND, pending.getKind())) {
                continue;
            }
            if (BooleanUtils.isTrue(pending.getReq())) {
                continue;
            }
            long atMs = System.currentTimeMillis();
            PendingToolCall marked;
            synchronized (submitLockFor(runId)) {
                PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
                if (fresh == null || !Strings.CS.equals(PendingToolCall.PENDING, fresh.getStatus())) {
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
        boolean prePublished = BooleanUtils.isTrue(pending.getReq());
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
        return parkAwait(state);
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
        try {
            PendingToolCall decided = reserveRequestSlot(runId, pending);
            if (decided != null) {
                AwaitPreparation preparation = new AwaitPreparation(timeoutSeconds, lease, leaseCreated, null, decided);
                abortAwait(runId, pending, preparation);
                return preparation;
            }
            SseChatEmitter out = this.registry.of(runId);
            if (!prePublished) {
                if (confirm) {
                    out.confirmRequest(pending);
                } else {
                    out.frontendToolRequest(pending, timeoutSeconds);
                }
            }
            return new AwaitPreparation(timeoutSeconds, lease, leaseCreated, out, null);
        } catch (RuntimeException ex) {
            abortAwait(runId, pending, lease, leaseCreated);
            throw ex;
        }
    }

    private PendingToolCall decidedRequestSlot(String runId, PendingToolCall pending) {
        synchronized (submitLockFor(runId)) {
            PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
            return fresh != null && fresh.resolved() ? consumeDecided(runId, pending.getToolCallId(), fresh) : null;
        }
    }

    private void abortAwait(String runId, PendingToolCall pending, AwaitPreparation preparation) {
        abortAwait(runId, pending, preparation.lease(), preparation.leaseCreated());
    }

    private void abortAwait(String runId, PendingToolCall pending, LeaseService.Lease lease, boolean leaseCreated) {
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
            handOffLease(state.lease, state.runId);
            return settled;
        }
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
            if (!Strings.CS.equals(PendingToolCall.PENDING, parked.getStatus())
                    || !Strings.CS.equals(PendingToolCall.KIND_FRONTEND, parked.getKind())) {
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

    private record AwaitPreparation(Integer timeoutSeconds, LeaseService.Lease lease, boolean leaseCreated,
                                    SseChatEmitter out, PendingToolCall decided) {
    }

    private final class AwaitState {

        private final String runId;
        private final PendingToolCall pending;
        private final boolean confirm;
        private final Integer timeoutSeconds;
        private final LeaseService.Lease lease;
        private final SseChatEmitter out;
        private final int renewEveryTicks;
        private final long startedAt;
        private final String sessionId;

        private AwaitState(String runId, PendingToolCall pending, boolean confirm, AwaitPreparation preparation,
                           long startedAt, String sessionId) {
            this.runId = runId;
            this.pending = pending;
            this.confirm = confirm;
            this.timeoutSeconds = preparation.timeoutSeconds();
            this.lease = preparation.lease();
            this.out = preparation.out();
            this.renewEveryTicks = leaseRenewEveryTicks();
            this.startedAt = startedAt;
            this.sessionId = sessionId;
        }

    }

    /**
     * <b>park 退出的原子生命周期切换</b>：与 {@code submitFrontendResult} 的"落库 → 回执帧"
     * 共用<b>同一把 run 条带锁</b>（{@link #submitLockFor(String)}）。
     */
    private PendingToolCall switchParkedLifecycle(String runId, PendingToolCall pending, LeaseService.Lease lease) {
        synchronized (submitLockFor(runId)) {
            // C2：非抛读口 —— 读失败不得把"还租 + park"整条路变成异常出口。
            PendingToolCall fresh = this.store.pendingLenient(runId, pending.getToolCallId());
            if (fresh != null && fresh.resolved()) {
                return fresh;
            }
            releaseCreatorLease(lease, runId);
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
     * 把续跑权<b>交棒</b>给驱动方（决策到达 / 前端超时两个出口同形）：不释放，续租转给调度器。
     *
     * <p>为什么含续租：等待方退出等待之后，继续驱动这一轮的是外层循环（已放行的工具要执行、
     * 后续帧要产出），"持有 + 续租"必须跟着驱动方走；终态由 {@code RunStore.save} 释放
     * （那里同时停掉续租任务）。
     *
     * <p><b>I7 存活判据</b>：续租任务每一拍先问"这一轮还需要我活着吗" —— 快照存在且<b>非终态</b>，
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
     * 排队期续租：in-flight 标记覆盖“已入池但 continuation 尚未收尾”；ACCEPTED 后不能只靠该标记，
     * 否则任务 finally 清 false 会误停已交棒的驱动续租，故用 OR 组合既有交棒判据。
     */
    private void markDrivingForDispatch(LeaseService.Lease lease, String runId, AtomicBoolean dispatchInFlight) {
        LeaseService holder = leases();
        if (holder == null || lease == null || runId == null) {
            return;
        }
        TenantUser identity = recordIdentityNow(runId);
        holder.markDriving(lease, () -> dispatchInFlight.get()
                || isStillDriving(runId, lease, identity), identity);
    }

    /**
     * 交棒后的存活判据（I7）：快照仍非终态，且本进程仍是该租约的主人。
     *
     * <p><b>轻量状态口</b>：回答"是否终态"若走 {@link RunStore#get}，要反序列化整份快照
     * （含整窗 {@code messageJson}），而这个判据在<b>续租线程</b>上每 {@code lease.renew-interval}
     * （默认 10s）跑一拍。这里改调 {@link RunStore#isSnapshotNotTerminal(String, TenantUser)}：
     * 只读轻量状态键（{@code ai:runstate:}，缺失才回退快照原文的顶层 {@code status}），口径不变 ——
     * <b>不存在/终态</b> ⇒ false；<b>读失败</b> ⇒ true（保守）。
     *
     * <p><b>身份</b>：本判据跑在续租线程上，那里没有请求身份；状态键按会话槽拼、读口要求记录身份复核。
     * 用显式记录身份的重载，否则带身份的轮次第一拍就 fail-closed ⇒ 判"驱动者已不在" ⇒ 提前还租 ⇒
     * 另一实例可接管（双驱动）。
     *
     * <p>读失败（Redis 抖动）按"仍活着"处理：判据误判为假会提前放掉一个正在跑的轮的续跑权，
     * 代价远大于多续一拍（续租本身会失败并走 {@code renewTick} 的既有降级）。
     */
    private boolean isStillDriving(String runId, LeaseService.Lease lease, TenantUser identity) {
        try {
            if (!this.store.isSnapshotNotTerminal(runId, identity)) {
                return false;
            }
            return this.store.heldRunEpoch(runId) == lease.epoch();
        } catch (Exception ex) {
            log.warn("could not verify driving lease state; assuming the run is still driving runId={}", runId, ex);
            return true;
        }
    }

    /**
     * 租约键 → runId（键形 {@code ai:lease:run:{c:<escaped-cid>}:<runId>}；不匹配返回 null =
     * 判据退化为恒真）。
     *
     * <p>反解一律交给 {@link RunStore#runIdFromLeaseKey(String)} —— 键形知识只留在 RunStore 一处。
     * 这里若自己 {@code substring(前缀长度)}，在租约键加上 {@code {c:<escaped-cid>}} tag 之后，
     * 那个写法会把 runId 反解错 ⇒ 存活判据读不到快照 ⇒ 每拍"判据转假"并释放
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
     * <p>两件事在<b>同一把提交锁内</b>完成（与 {@link #submitFrontendResult}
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
     * 未决 park 出口只归还创建者租约，返回 {@code null}。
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
            if (fresh != null && fresh.resolved()) {
                return consumeDecided(runId, pending.getToolCallId(), fresh);
            }
            long atMs = System.currentTimeMillis();
            PendingToolCall marked = this.store.markRequestEmitted(runId, pending.getToolCallId(), atMs);
            if (marked != null && marked.resolved()) {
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
     * 已决分支的统一收尾：留日志后把条目交给调用方消费。
     */
    private PendingToolCall consumeDecided(String runId, String toolCallId, PendingToolCall decided) {
        log.info("entry already decided; skipping request frame (consuming the existing decision) runId={} toolCallId={} status={}", runId, toolCallId,
                decided.getStatus());
        return decided;
    }

    /**
     * park 退出时的取消收尾交棒：<b>只有</b>本进程这一拍已无法写（租约不可确认 / 确定丢租 /
     * fence 越过本进程）才交棒。
     *
     * <p>判据复用唯一写门 {@link RunStore#permittedToWrite(String, String)}（与快照、帧、台账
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
            log.warn("could not check write permission for cancel handoff; treating the run as unwritable runId={}",
                    runId, ex);
            writable = false;
        }
        if (writable) {
            return;
        }
        try {
            boolean handed = this.cancelFinalizer.handOff(runId, CancelledRunFinalizer.CAUSE_PARK_EXIT);
            log.warn("park cancel: no write access in this process, cancel closeout handed off (receiver re-acquires the lease and writes CANCELLED plus the final frame; this thread emits no more frames) runId={} handed={}", runId, handed);
        } catch (RuntimeException ex) {
            log.warn("park cancel hand-off failed (cancel fact remains in ai:cancel:{c:<escaped-cid>}:<runId>) runId={}", runId, ex);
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
        if (Strings.CS.equals(PendingToolCall.PENDING, fresh.getStatus())) {
            fresh.setStatus(PendingToolCall.CANCELLED);
            fresh.setOutcome(ToolOutcome.CANCELLED.wire());
            fresh.setCode(ToolOutcome.CODE_RUN_CANCELLED);
            fresh.setReason("RUN_CANCELLED");
            fresh.setExecuted(false);
            fresh.setResolvedAtMs(System.currentTimeMillis());
            fresh.setResultText("本轮对话已被用户取消，该工具未执行。");
            if (!this.store.cancelPending(runId, fresh)) {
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
        if (!Strings.CS.equals(PendingToolCall.PENDING, fresh.getStatus())) {
            return new ExpiryResult(fresh, false, ExpiryEmission.NOT_ATTEMPTED, ExpiryEmission.NOT_ATTEMPTED);
        }
        PendingToolCall timedOut = applyFrontendTimeout(fresh, timeoutSeconds);
        RunStore.DecisionClaim claim = this.store.tryApplyDecision(runId, timedOut);
        if (claim == null) {
            return writeFrontendTimeout(runId, timedOut, timeoutSeconds);
        }
        if (!claim.won()) {
            PendingToolCall current = this.store.pendingLenient(runId, pending.getToolCallId());
            PendingToolCall entry = ObjectUtils.getIfNull(current, pending);
            if (Strings.CS.equals(PendingToolCall.PENDING, entry.getStatus()) && isStaleExpiryClaim(claim.recorded())) {
                PendingToolCall raw = rawOr(entry, runId, pending.getToolCallId());
                if (Strings.CS.equals(PendingToolCall.PENDING, raw.getStatus())) {
                    PendingToolCall repaired = applyFrontendTimeout(raw, timeoutSeconds);
                    RunStore.DecisionClaim repair = this.store.tryRepairDecision(runId, repaired, claim.recorded());
                    if (repair != null && repair.won()) {
                        continueViaRecovery(runId, RecoveryCoordinator.ContinuationCause.FRONTEND_TIMEOUT);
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
        if (ArrayUtils.getLength(parts) < 2 || !Strings.CS.equals(PendingToolCall.TIMEOUT, parts[0])) {
            return false;
        }
        try {
            long atMs = Long.parseLong(parts[1]);
            return atMs > 0L && System.currentTimeMillis() - atMs > EXPIRY_CLAIM_STALE_MS;
        } catch (NumberFormatException ex) {
            log.warn("expiry claim guard timestamp is not numeric; treating it as not stale recordedLength={}",
                    StringUtils.length(recorded), ex);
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
            if (LogSampling.canAcquire("confirm-raw-pending-read")) {
                log.warn("could not read raw pending entry; using the copy already read runId={} toolCallId={}", runId, toolCallId, ex);
            }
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
        continueViaRecovery(runId, RecoveryCoordinator.ContinuationCause.FRONTEND_TIMEOUT);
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
     * <b>I4：park 之后按 {@code expiresAt} 调度前端回执到期收敛</b>。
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
        long atMs = pending.getAtMs() == null || pending.getAtMs() <= 0 ? System.currentTimeMillis() : pending.getAtMs();
        Long expiresAt = pending.getExpiresAt();
        long deadlineMs = expiresAt == null || expiresAt <= 0 ? atMs + timeoutSeconds * 1000L : expiresAt;
        long delayMs = Math.max(0L, deadlineMs - System.currentTimeMillis());
        String toolCallId = pending.getToolCallId();
        String toolName = pending.getName();
        // 身份随任务携带（提交时刻的记录身份）：到期裁决跑在定时线程上，那里<b>没有</b>请求身份，
        // 而快照/待决条目按会话槽拼键、读口要求当前身份复核 —— 在任务体里现读快照会直接失败（无身份时 get 抛出异常 ⇒ 永不收敛）。
        TenantUser identity = recordIdentityNow(runId);
        scheduleParkedFrontendExpiryAttempt(runId, toolCallId, toolName, timeoutSeconds, identity, delayMs, 0);
    }

    private void scheduleParkedFrontendExpiryAttempt(String runId, String toolCallId, String toolName,
                                                     int timeoutSeconds, TenantUser identity, long delayMs, int retryAttempt) {
        try {
            this.retryScheduler.schedule(() -> runParkedFrontendExpiry(runId, toolCallId, toolName, timeoutSeconds,
                    identity, retryAttempt), Duration.ofMillis(delayMs));
        } catch (RuntimeException ex) {
            log.warn("frontend receipt expiry after park was not scheduled runId={} toolCallId={} retryAttempt={} (shared recovery can retry later)",
                    runId, toolCallId, retryAttempt, ex);
        }
    }

    private void runParkedFrontendExpiry(String runId, String toolCallId, String toolName, int timeoutSeconds,
                                         TenantUser identity, int retryAttempt) {
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
            ExpiryResult result = claimParkedFrontendExpiry(runId, toolCallId, toolName, timeoutSeconds, identity,
                    retryAttempt);
            if (result != null) {
                completeParkedFrontendExpiry(runId, toolCallId, toolName, timeoutSeconds, identity, result);
            }
        }
    }

    private ExpiryResult claimParkedFrontendExpiry(String runId, String toolCallId, String toolName,
                                                   int timeoutSeconds, TenantUser identity, int retryAttempt) {
        try {
            RunSnapshot snapshot = this.store.get(runId);
            if (snapshot == null) {
                log.warn("frontend receipt expiry after park cannot read run snapshot (treated as unowned/expired, no state change) runId={} toolCallId={} identity={}", runId, toolCallId, identity);
                return null;
            }
            PendingToolCall fresh = this.store.pendingLenient(runId, toolCallId);
            if (fresh == null || !Strings.CS.equals(PendingToolCall.PENDING, fresh.getStatus())) {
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
        } catch (RuntimeException ex) {
            retryParkedFrontendExpiryDecision(runId, toolCallId, toolName, timeoutSeconds, identity, retryAttempt + 1,
                    ex);
            return null;
        }
    }

    private void completeParkedFrontendExpiry(String runId, String toolCallId, String toolName, int timeoutSeconds,
                                              TenantUser identity, ExpiryResult result) {
        PendingToolCall expired = result.entry();
        settleParkedToolCall(runId, expired, expired.getResultText());
        traceParkedFrontendExpiry(runId, toolCallId, toolName, timeoutSeconds, null);
        log.info("frontend receipt expired after park; entry converged runId={} toolCallId={} tool={} timeoutS={} frameState={} traceState={} (recovery continuation follows; no decision, result frame or decision trace is repeated)",
                runId, toolCallId, toolName, timeoutSeconds, result.frameState(), result.traceState());
    }


    private void retryParkedFrontendExpiryDecision(String runId, String toolCallId, String toolName,
                                                   int timeoutSeconds, TenantUser identity, int retryAttempt,
                                                   RuntimeException failure) {
        int maxRetries = this.properties.getPark().getMaxDispatchRetries();
        if (retryAttempt > maxRetries) {
            log.error("frontend receipt expiry decision failed after {} bounded retries runId={} toolCallId={} (this instance did not obtain a converged expiry result; shared recovery can retry later)",
                    maxRetries, runId, toolCallId, failure);
            return;
        }
        Duration delay = dispatchRetryDelay(retryAttempt);
        log.warn("frontend receipt expiry decision failed; scheduling bounded retry {}/{} runId={} toolCallId={} delayMs={}",
                retryAttempt, maxRetries, runId, toolCallId, delay.toMillis(), failure);
        scheduleParkedFrontendExpiryAttempt(runId, toolCallId, toolName, timeoutSeconds, identity, delay.toMillis(),
                retryAttempt);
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
     * <p>调用方负责该轮<b>记录身份</b>的作用域（扫描线程用 {@code RunIdentityScope}；
     * HTTP 重挂线程本来就有身份）。读失败/写失败只留日志、不改变任何状态。
     *
     * @return 本拍由本实例收敛的条目数（0 = 没有到期条目，或都已被别的写者取得）
     */
    public int convergeExpiredParkedFrontend(String runId) {
        if (StringUtils.isBlank(runId)) {
            return 0;
        }
        List<PendingToolCall> pendings;
        try {
            pendings = this.store.pendingsLenient(runId);
        } catch (RuntimeException ex) {
            log.warn("park expiry convergence could not read pending entry (not consumed this tick; retry next tick) runId={}", runId, ex);
            return 0;
        }
        long now = System.currentTimeMillis();
        int converged = 0;
        for (PendingToolCall pending : pendings) {
            if (convergeExpiredFrontendEntry(runId, pending, now)) {
                converged++;
            }
        }
        if (converged > 0) {
            log.info("park expiry convergence done runId={} entries={} (cards closed only; no resume dispatched)",
                    runId, converged);
        }
        return converged;
    }

    private boolean convergeExpiredFrontendEntry(String runId, PendingToolCall pending, long now) {
        if (!Strings.CS.equals(PendingToolCall.PENDING, pending.getStatus())
                || !Strings.CS.equals(PendingToolCall.KIND_FRONTEND, pending.getKind())) {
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
        REJECTED,

        /**
         * 结果携带的执行令牌与条目当前令牌不符（含缺失）：状态<b>未变</b>、不写 guard、不执行。
         *
         * <p>为什么单独一类：令牌不符通常意味着"这次结果属于已经作废的请求帧"（重复 reissue
         * 换发过令牌）或"另一个页签抢到了认领"，它不是内容不合法，不能用 {@link #REJECTED}
         * 的"修正后重试"语义糊过去。
         */
        TOKEN_MISMATCH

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
     * （HTTP 线程必须立即返回），此刻 {@code RecoveryCoordinator} 的真实结局还不存在。
     * 真实的续跑结局由触发任务在执行时按 {@code RecoveryExecutionResult} 的 outcome 留痕；
     * 本记录只回答"这次外部输入有没有把续跑派出去、没派出是因为什么"，这正是调用方与排障需要知道的。
     *
     * @param triggered 是否已把续跑动作派给轻量执行器
     * @param outcome   投递结论（机器可读）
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
                : (Strings.CS.equals(PendingToolCall.KIND_FRONTEND, pending.getKind()) ? "frontend" : "confirm");
        // timeoutS：本条目等待上限（none = 无上限）；与 approval_suspend 的同一把尺（suspendWaitSeconds）
        Integer timeoutS = pending == null ? null : suspendWaitSeconds(pending);
        long resolvedAtMs = pending == null ? 0L : pending.getResolvedAtMs();
        // suspendMs = 挂起开始（arm，即 suspended 帧之前）→ 决策；与 waitedMs（单张卡送达 → 决策）区分：
        // 一批多卡时后面的卡 suspendMs 明显更长（它在前几张卡的等待里排过队）
        long suspendStartedAtMs = 0L;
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
     * <p>为什么写路径必须看原始态：I2① 之后 {@code pending()} 会把 guard 结论合进返回值 ——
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
    private Submission convergeOnDecided(String runId, String toolCallId, String recorded, ClaimToken claim) {
        String decidedStatus = statusOfDecision(recorded);
        // 用"原始"条目：pending() 已经把 guard 结论合进返回值（I2① 的读侧收敛），
        // 拿合并后的视图判断"要不要补齐"就永远看不到该补的那一态。
        PendingToolCall pending = this.store.pendingRaw(runId, toolCallId);
        if (pending == null) {
            return new Submission(Outcome.NOT_FOUND, null, false, null);
        }
        if (!Strings.CS.equals(PendingToolCall.PENDING, pending.getStatus())) {
            return new Submission(Outcome.DUPLICATE, pending, false, null);
        }
        if (decidedStatus == null || !RunStore.isDecisionStatusMergeable(decidedStatus)) {
            // I1：不可重建的结论（APPROVED / FRONTEND_RESULT）<b>不写裸状态</b> —— 前者需要执行侧字段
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
        if (Strings.CS.equals(PendingToolCall.REJECTED, decidedStatus)) {
            pending.setOutcome(ToolOutcome.REJECTED.wire());
            pending.setCode(null);
            pending.setResultText("用户拒绝了该操作，工具未执行。");
        } else if (Strings.CS.equals(PendingToolCall.FRONTEND_CANCELLED, decidedStatus)) {
            pending.setOutcome(ToolOutcome.CANCELLED.wire());
            pending.setCode(ToolOutcome.CODE_FRONTEND_CANCELLED);
        } else if (Strings.CS.equals(PendingToolCall.CANCELLED, decidedStatus)) {
            pending.setOutcome(ToolOutcome.CANCELLED.wire());
            pending.setCode(ToolOutcome.CODE_RUN_CANCELLED);
        }
        RunStore.DecisionClaim repair = this.store.tryRepairDecision(runId, pending, recorded, claim);
        if (repair == null) {
            synchronized (submitLockFor(runId)) {
                this.store.putPending(runId, pending, claim);
            }
        } else if (!repair.won()) {
            PendingToolCall current = this.store.pendingRaw(runId, toolCallId);
            return new Submission(current == null ? Outcome.NOT_FOUND : Outcome.DUPLICATE, current, false, null);
        }
        log.warn("decision guard already held by another writer (rejected as idempotent; entry reconciled from WAL, no receipt frame re-sent) runId={} toolCallId={} guard={}",
                runId, toolCallId, recorded);
        // I2②：补出来的结论必须有驱动者 —— 否则这张卡停在"已决 + 没人推进"（尤其确认门没有超时兜底）。
        // 走的就是死卡兜底同一条判定（woke=false：本进程确实没有等待方，否则会走到 WOKE/ACTIVE_LATCH 分支）。
        return new Submission(Outcome.DUPLICATE, pending, false, null, ResumeTrigger.notApplicable());
    }

    /**
     * guard 原值 {@code <status>|<atMs>|<instanceId>} → status；格式不认识返回 null。
     */
    private static String statusOfDecision(String recorded) {
        if (StringUtils.isBlank(recorded)) {
            return null;
        }
        String status = StringUtils.substringBefore(recorded, "|");
        return StringUtils.isBlank(status) ? null : status;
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
        return submitFrontendResult(runId, toolCallId, result, source, cancelled, outcome, code, null, null);
    }

    /**
     * 带回执行令牌与认领者的回灌入口：自动前端条目的结果必须同时来自该条目<b>当前</b>的
     * 令牌与认领页签。
     *
     * @param executionToken 认领时使用的执行令牌；HITL 表单与未签发令牌的条目可为 {@code null}
     * @param claimantId     认领时的页签标识；与令牌成对校验
     */
    public Submission submitFrontendResult(String runId, String toolCallId, String result, String source,
                                           boolean cancelled, String outcome, String code, String executionToken,
                                           String claimantId) {
        Submission submission = doSubmitFrontendResult(runId, toolCallId, result, source, cancelled, outcome, code,
                executionToken, claimantId);
        traceDecision(runId, toolCallId, cancelled ? "frontend_cancel" : "frontend_result", submission.pending(),
                String.valueOf(submission.outcome()), "user");
        return submission;
    }

    /**
     * 快照恢复后的自动前端请求重发结果。
     */
    public record FrontendReissue(boolean accepted, String outcome, long runEpoch, long snapshotVersion,
                                  List<Map<String, Object>> reissued, List<Map<String, Object>> skipped) {
    }

    /**
     * <b>post-snapshot 自动前端请求重发</b>（单一口径：只有未认领的自动条目会被重发）。
     *
     * <p>快照整体替换后，客户端只从快照 {@code coveredSeq} 续传；此前已经发出的
     * {@code frontend_tool_request} 帧不再重放，因此需要服务端按<b>权威 pending</b>重新发一张
     * 带新序号的请求帧。重发不是重放：它只针对"仍在等、还没人认领、还没有终态结果"的自动条目，
     * 并换发新的执行令牌 —— 同一快照版本只允许一个重发赢家（令牌换发与快照版本同槽 CAS），
     * 于是重复调用不会产生可重复执行的后果。
     *
     * <p>HITL 表单不在此列：等的是人输入，不是可以自动重放的浏览器动作。
     *
     * @param snapshotVersion 调用方快照的版本；与当前版本不符 ⇒ {@code STALE}（客户端应重取快照）
     */
    public FrontendReissue reissueFrontendRequests(String runId, long runEpoch, long snapshotVersion) {
        FrontendReissue rejection = reissueRejection(runId, runEpoch, snapshotVersion);
        if (rejection != null) {
            return rejection;
        }
        List<Map<String, Object>> reissued = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        List<ReissueCandidate> minted = new ArrayList<>();
        MintPhase mintPhase = mintReissueTokens(runId, runEpoch, snapshotVersion, reissueCandidates(runId), minted,
                skipped);
        if (mintPhase.lockedOut()) {
            // 一条都没签发成功：没有副作用，可以整体判 STALE。
            return new FrontendReissue(false, "STALE", runEpoch, mintPhase.version(), reissued, skipped);
        }
        SseChatEmitter out = this.registry.of(runId);
        if (!CollectionUtils.isEmpty(minted)) {
            // 脚本已直接推进权威快照版本：本实例旧投影必须先作废，否则下一帧会以旧版本物化。
            out.invalidateProjectionForClaim();
        }
        for (ReissueCandidate candidate : minted) {
            emitReissueFrame(out, candidate, reissued, skipped);
        }
        long finalVersion = authoritativeSnapshotVersion(runId, mintPhase.version());
        String outcome = reissueOutcome(CollectionUtils.isEmpty(reissued), CollectionUtils.isEmpty(skipped));
        return new FrontendReissue(true, outcome, runEpoch, finalVersion, reissued, skipped);
    }

    /**
     * 前置校验：轮次存在、未取消、仍在挂起、epoch 一致。任一不满足都返回不可重发的结论。
     */
    private FrontendReissue reissueRejection(String runId, long runEpoch, long snapshotVersion) {
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot == null) {
            return new FrontendReissue(false, "NOT_FOUND", runEpoch, snapshotVersion, List.of(), List.of());
        }
        if (Strings.CS.equals(RunSnapshot.CANCELLED, snapshot.getStatus())) {
            return new FrontendReissue(false, "CANCELLED", runEpoch, snapshotVersion, List.of(), List.of());
        }
        if (!Strings.CS.equals(RunSnapshot.SUSPENDED, snapshot.getStatus())) {
            String outcome = isTerminalStatus(snapshot.getStatus()) ? "TERMINAL" : "NOT_SUSPENDED";
            return new FrontendReissue(false, outcome, runEpoch, snapshotVersion, List.of(), List.of());
        }
        if (snapshot.getRunEpoch() != runEpoch) {
            return new FrontendReissue(false, "STALE", runEpoch, snapshotVersion, List.of(), List.of());
        }
        return null;
    }

    /**
     * 严格筛选候选：读不出 pending 直接抛（调用方 503），读出的按请求时刻稳定排序。
     */
    private List<PendingToolCall> reissueCandidates(String runId) {
        List<PendingToolCall> candidates = new ArrayList<>();
        for (PendingToolCall pending : this.store.pendings(runId)) {
            if (isReissuableFrontend(pending)) {
                candidates.add(pending);
            }
        }
        candidates.sort(Comparator.comparingLong(PendingToolCall::getRequestedAtMs)
                .thenComparing(PendingToolCall::getToolCallId));
        return candidates;
    }

    /**
     * 第一阶段：只换发令牌、不发帧。版本链 N→N+1→… 在本阶段单调推进，不会被发帧物化的 +2 打断。
     */
    private MintPhase mintReissueTokens(String runId, long runEpoch, long version, List<PendingToolCall> candidates,
                                        List<ReissueCandidate> minted, List<Map<String, Object>> skipped) {
        for (PendingToolCall pending : candidates) {
            String token = UUID.randomUUID().toString();
            RunStore.FrontendTokenMint mint = this.store.mintFrontendExecutionToken(runId, runEpoch,
                    pending.getToolCallId(), token, version);
            if (mint.snapshotVersion() > 0L) {
                // 失败结果的版本可能是 0：绝不能把它当成新的期望版本。
                version = mint.snapshotVersion();
            }
            if (mint.minted()) {
                minted.add(new ReissueCandidate(pending, token));
                continue;
            }
            skipped.add(skippedEntry(pending.getToolCallId(), mint.outcome()));
            if (Strings.CS.equals("STALE", mint.outcome())) {
                return new MintPhase(version, CollectionUtils.isEmpty(minted));
            }
        }
        return new MintPhase(version, false);
    }

    /**
     * 第二阶段：逐条发帧。归档失败的条目只进 {@code skipped}，不得带着令牌冒充"已重发"。
     */
    private void emitReissueFrame(SseChatEmitter out, ReissueCandidate candidate, List<Map<String, Object>> reissued,
                                  List<Map<String, Object>> skipped) {
        PendingToolCall pending = candidate.pending();
        pending.setExecutionToken(candidate.token());
        if (!out.frontendToolRequest(pending, suspendWaitSeconds(pending))) {
            skipped.add(skippedEntry(pending.getToolCallId(), "FRAME_NOT_ARCHIVED"));
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("toolCallId", pending.getToolCallId());
        entry.put("name", pending.getName());
        entry.put("executionToken", candidate.token());
        reissued.add(entry);
    }

    private static Map<String, Object> skippedEntry(String toolCallId, String outcome) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("toolCallId", toolCallId);
        entry.put("outcome", outcome);
        return entry;
    }

    /**
     * 发帧后以权威 {@code ai:uiver} 为准：mint 阶段的末版本会被帧物化继续推进，不能返回中间旧值。
     */
    private long authoritativeSnapshotVersion(String runId, long fallback) {
        Long current = this.store.readUiSnapshotVersion(runId);
        return current == null ? fallback : current;
    }

    private static String reissueOutcome(boolean nothingReissued, boolean nothingSkipped) {
        if (nothingReissued) {
            return "NOTHING_TO_REISSUE";
        }
        return nothingSkipped ? "REISSUED" : "PARTIAL";
    }

    private record ReissueCandidate(PendingToolCall pending, String token) {
    }

    private record MintPhase(long version, boolean lockedOut) {
    }

    /**
     * 自动前端条目：仍 PENDING、请求帧已发、未认领未执行、没有终态结果、非 HITL。
     */
    private static boolean isReissuableFrontend(PendingToolCall pending) {
        return pending.isKind(PendingToolCall.KIND_FRONTEND)
                && !pending.isHitl()
                && Strings.CS.equals(PendingToolCall.PENDING, pending.getStatus())
                && BooleanUtils.isTrue(pending.getReq())
                && !pending.isExecuted()
                && !pending.isClaimed()
                && StringUtils.isBlank(pending.getResultText());
    }

    private static boolean isTerminalStatus(String status) {
        return Strings.CS.equals(RunSnapshot.DONE, status) || Strings.CS.equals(RunSnapshot.FAILED, status)
                || Strings.CS.equals(RunSnapshot.CANCELLED, status);
    }

    /**
     * 自动前端工具的执行认领（唯一胜者）：身份、epoch、fence、令牌与快照版本同槽原子推进。
     *
     * <p>认领后进程崩溃<b>不会</b>自动解认领：同一 claimant 用同一令牌重试仍是 {@code WON}（且仍要求
     * 条目未结算），其它 claimant 一律 {@code LOST}；本轮要么由原页签交回结果，要么按取消/到期收敛。
     */
    public RunStore.FrontendClaim claimFrontendTool(String runId, long runEpoch, String toolCallId,
                                                    String claimantId, String executionToken) {
        RunStore.FrontendClaim claim = this.store.claimFrontendExecution(runId, runEpoch, toolCallId, claimantId,
                executionToken);
        if (claim.isWon()) {
            this.registry.of(runId).invalidateProjectionForClaim();
        }
        return claim;
    }

    /**
     * 结果携带的令牌/认领者是否与条目当前事实不符。
     *
     * <p>只有<b>已签发令牌</b>的条目（自动前端工具经历 reissue 后）要求两者一致：令牌证明"哪一版请求帧"，
     * 认领者证明"哪个页签"——拿同一令牌的另一个页签也不能替认领者交结果。未签发令牌的条目
     * （首次请求的自动工具、HITL 表单）不受约束 —— HITL 结果没有可认领的自动执行。
     */
    public static boolean isExecutionTokenMismatch(PendingToolCall pending, String executionToken,
                                                   String claimantId) {
        if (StringUtils.isBlank(pending.getExecutionToken())) {
            return false;
        }
        return !Strings.CS.equals(pending.getExecutionToken(), executionToken)
                || !Strings.CS.equals(pending.getClaimantId(), claimantId);
    }

    /**
     * 本次前端结果是否走 claim-aware 写口：条目已被服务端令牌认领（claim WON 写了 epoch/认领者），
     * 且请求携带的令牌与认领者与条目一致。未签发令牌的实时/HITL 结果不满足此条件，保持旧写口。
     */
    private static boolean isClaimedFrontendResultEligible(PendingToolCall pending, String claimantId,
                                                           String executionToken) {
        return pending.getClaimedEpoch() > 0L
                && StringUtils.isNotBlank(executionToken)
                && StringUtils.isNotBlank(claimantId)
                && Strings.CS.equals(pending.getExecutionToken(), executionToken)
                && Strings.CS.equals(pending.getClaimantId(), claimantId);
    }

    /**
     * 前端结果 / dismiss 决策结算前的会话 claim（claim gate 旁路修复）。
     *
     * <p>取得失败（未装配、被其它实例持有、状态不可确认、runId 不合法、身份不可用）一律抛
     * {@link AiStateUnavailableException} 失败关闭：调用方不会写 decided guard、不会改 pending、
     * 不会发回执帧，也绝不把"没拿到 claim"报成 {@code ACCEPTED}。
     *
     * <p>请求线程通常自带身份；没有请求身份的驱动线程按 run 记录身份建立
     * {@link RunIdentityScope}（与恢复/续跑入口同一口径），不伪造默认租户。
     */
    private ClaimToken acquireDecisionClaim(String runId, String kind) {
        ClaimCoordinator claims = this.claimCoordinator;
        if (claims == null) {
            log.warn("frontend decision refused: conversation claim coordinator not wired runId={} kind={}",
                    runId, kind);
            throw new AiStateUnavailableException("conversation claim coordinator unavailable runId=" + runId);
        }
        if (RequestContextUtils.currentOrNull() != null) {
            return tryClaimDecision(claims, runId, kind);
        }
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot == null || !RunIdentityScope.isUsable(snapshot.getTenantId(), snapshot.getUserId())) {
            log.warn("frontend decision refused: run identity unavailable runId={} kind={}", runId, kind);
            throw new AiStateUnavailableException("run identity unavailable for conversation claim runId=" + runId);
        }
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(snapshot.getTenantId(), snapshot.getUserId())) {
            return tryClaimDecision(claims, runId, kind);
        }
    }

    private ClaimToken tryClaimDecision(ClaimCoordinator claims, String runId, String kind) {
        String conversationId;
        try {
            conversationId = RunIds.conversationIdOf(runId);
        } catch (IllegalArgumentException ex) {
            log.warn("frontend decision refused: malformed runId={} kind={}", runId, kind);
            throw new AiStateUnavailableException("malformed runId for conversation claim runId=" + runId, ex);
        }
        String owner = StringUtils.defaultIfBlank(this.store.instanceId(), "gate") + "-" + kind + "-"
                + UUID.randomUUID();
        Optional<ClaimToken> acquired = claims.tryClaim(new ClaimRequest(conversationId, runId, kind, owner));
        if (acquired.isEmpty()) {
            log.warn("frontend decision refused: conversation claim held elsewhere runId={} kind={}", runId, kind);
            throw new AiStateUnavailableException("conversation claim held elsewhere runId=" + runId);
        }
        return acquired.get();
    }

    /**
     * 释放决策 claim（恰一次、先于 continuation）：释放失败只 WARN —— 决策已落库，
     * 不得让清理异常改变调用方看到的结局；TTL 到期会回收残留 claim。
     */
    private void releaseDecisionClaim(String runId, ClaimToken claim) {
        ClaimCoordinator claims = this.claimCoordinator;
        if (claim == null || claims == null) {
            return;
        }
        try {
            claims.release(RunIds.conversationIdOf(runId), claim);
        } catch (RuntimeException ex) {
            log.warn("frontend decision claim release failed runId={} (decision already persisted)", runId, ex);
        }
    }

    private boolean emitFrontendDecision(String runId, String toolCallId, PendingToolCall pending,
                                         RunStore.DecisionClaim claim, ClaimToken sessionClaim, String resultText) {
        synchronized (submitLockFor(runId)) {
            if (claim == null) {
                this.store.putPending(runId, pending, sessionClaim);
            }
            // ===== 决策侧帧册收口（suspend-kill-a 的 FRONTEND_RESULT 残支）=====
            // 前端卡的结局帧由本方法发出、<b>早于</b>续跑 —— 续跑侧再补只会排在 result 之后，
            // 所以补发点必须在这里：同一把 submitLock 内、发结局帧之前。判据是事件日志（跨实例），
            // 原实例的 tool_start 已在归档则一条不补。写出器取 registry.of(runId) 这同一个身份，
            // 保证补发帧与结局帧走同一条取号/落档/订阅扇出路径。
            // 决策幂等不受影响：原子决策已决出唯一写者，重复回灌在上面就返回。
            SseChatEmitter out = this.registry.of(runId);
            try {
                if (out.isToolStartEmitted(pending)) {
                    log.info("decision side re-sent missing tool_start runId={} toolCallId={} name={}", runId, toolCallId,
                            pending.getName());
                }
            } catch (RuntimeException ex) {
                // 补发是帧册修复面：失败只 WARN，绝不改变决策语义（落库与唤醒都必须照常完成）
                log.warn("decision side failed to re-send tool_start (decision unaffected) runId={} toolCallId={}", runId, toolCallId, ex);
            }
            out.frontendToolResult(pending, resultText);
            return false;
        }
    }

    /**
     * 回灌的写入本体（{@link #submitFrontendResult} 去掉结构化留痕的那一层）。
     */
    private Submission doSubmitFrontendResult(String runId, String toolCallId, String result, String source,
                                              boolean cancelled, String outcome, String code, String executionToken,
                                              String claimantId) {
        PendingToolCall pending = pendingForWrite(runId, toolCallId);
        if (pending == null) {
            return new Submission(Outcome.NOT_FOUND, null, false, null);
        }
        // 入口 kind 校验：错入口在"取消/复核/写 guard"之前就返回 ——
        // 放弃（cancelled=true）也一样，否则确认门条目会被写成"用户放弃了前端表单"。
        if (isKindMismatch(pending, PendingToolCall.KIND_FRONTEND, "frontend-tool-result")) {
            return new Submission(Outcome.TOOL_KIND_MISMATCH, pending, false, null);
        }
        if (!Strings.CS.equals(PendingToolCall.PENDING, pending.getStatus())) {
            // 已持久化的 FRONTEND_RESULT/FRONTEND_CANCELLED 仍需要模型消费：重复回灌自身幂等补触发。
            continueForRecoverableFrontendOutcome(runId, toolCallId, pending.getStatus());
            return new Submission(Outcome.DUPLICATE, pending, false, null);
        }
        if (isExecutionTokenMismatch(pending, executionToken, claimantId)) {
            log.warn("frontend tool result rejected by claim token runId={} toolCallId={} name={}",
                    runId, toolCallId, pending.getName());
            return new Submission(Outcome.TOKEN_MISMATCH, pending, false, null);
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
        return submitAcceptedFrontendResult(runId, toolCallId, pending, result, source, outcome, code, verdict,
                executionToken, claimantId);
    }

    private Submission submitAcceptedFrontendResult(String runId, String toolCallId, PendingToolCall pending,
                                                    String result, String source, String outcome, String code,
                                                    FrontendToolGuard.Verdict verdict, String executionToken,
                                                    String claimantId) {
        String resultText = applyFrontendResultPayload(pending, outcome, code, source, result, verdict);
        FrontendDecisionRoute route = writeFrontendDecision(runId, toolCallId, pending, resultText,
                executionToken, claimantId);
        // ===== 校验与消费分离（2026-10-29 修复批）=====
        // 已持久化且需模型消费的前端结局（含收敛/重复路径）在 claim 释放后幂等补触发。
        continueForRecoverableFrontendOutcome(runId, toolCallId, route.decidedStatus());
        if (route.converged() != null) {
            return route.converged();
        }
        return new Submission(Outcome.ACCEPTED, pending, route.woke(), null, ResumeTrigger.notApplicable());
    }

    /**
     * 物化受理的前端结果字段（outcome/code/reason/resultText/时间），返回 resultText。
     */
    private static String applyFrontendResultPayload(PendingToolCall pending, String outcome, String code,
                                                     String source, String result,
                                                     FrontendToolGuard.Verdict verdict) {
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        ToolOutcome declared = ToolOutcome.fromWire(outcome);
        // 表单已通过结构化复核并被本入口受理；空对象与留空提交同样是确定结果。
        // 其它工具及显式 UNKNOWN 仍不得推断成功。
        if (declared == null && verdict != null && verdict.accepted()
                && Strings.CS.equals(AiToolNames.GENERATIVE_FORM, pending.getName())) {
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
        return resultText;
    }

    private record FrontendDecisionRoute(boolean woke, String decidedStatus, Submission converged) {
    }

    /**
     * 在会话 claim 下写前端决策：非胜出且已有真实 guard 时收敛为幂等结论；claim 恰一次释放。
     */
    private FrontendDecisionRoute writeFrontendDecision(String runId, String toolCallId, PendingToolCall pending,
                                                        String resultText, String executionToken,
                                                        String claimantId) {
        ClaimToken sessionClaim = acquireDecisionClaim(runId, "frontend-result");
        boolean woke = false;
        String decidedStatus = PendingToolCall.FRONTEND_RESULT;
        Submission converged = null;
        try {
            RunStore.DecisionClaim claim = isClaimedFrontendResultEligible(pending, claimantId, executionToken)
                    ? this.store.tryApplyClaimedFrontendResult(runId, pending, claimantId, executionToken,
                    sessionClaim)
                    : this.store.tryApplyDecision(runId, pending, sessionClaim);
            if (claim != null && !claim.won()) {
                if (claim.recorded() == null) {
                    // 非幂等已决：claim 丢失 / 组合写门拒绝没有真实 decided guard，
                    // 不得包装成 DUPLICATE 或 ACCEPTED —— 明确报不可用，guard 与 pending 均不变。
                    log.warn("frontend result decision refused: conversation claim lost or write gate rejected runId={} toolCallId={}",
                            runId, toolCallId);
                    throw new AiStateUnavailableException("conversation claim lost before decision write runId="
                            + runId);
                }
                decidedStatus = statusOfDecision(claim.recorded());
                converged = convergeOnDecided(runId, toolCallId, claim.recorded(), sessionClaim);
            } else {
                woke = emitFrontendDecision(runId, toolCallId, pending, claim, sessionClaim, resultText);
                // park 结算候选发点：不判 woke（实例内事实），由 ai:observed 首写者仲裁；必须在提交锁之外。
                if (canPublishRequestsAheadOfLoop()) {
                    settleParkedToolCall(runId, pending, resultText);
                }
            }
        } finally {
            // 恰一次释放，且必须先于 continuation —— 续跑入口自己重新取 claim。
            releaseDecisionClaim(runId, sessionClaim);
        }
        return new FrontendDecisionRoute(woke, decidedStatus, converged);
    }

    /**
     * 第一个认领该工具名的复核器的回灌判定；没有复核器返回 null（= 该工具不受闸门约束）。
     */
    private FrontendToolGuard.Verdict inspectResult(String runId, PendingToolCall pending, String result,
                                                    String outcome, boolean cancelled) {
        for (FrontendToolGuard guard : this.frontendGuards) {
            if (guard.isSupported(pending.getName())) {
                return guard.inspectResult(runId, pending.getToolCallId(), pending.getArguments(), result, outcome, cancelled);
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
        // 与回灌同一口径：dismiss 的决策写也必须持有真实会话 claim；拿不到就失败关闭
        // （不改 pending、不占 guard、不发结局帧），绝不以 lease-only 写口落库。
        ClaimToken sessionClaim = acquireDecisionClaim(runId, "dismiss");
        String decidedStatus = PendingToolCall.FRONTEND_CANCELLED;
        Submission routed;
        try {
            RunStore.DecisionClaim claim = this.store.tryApplyDecision(runId, pending, sessionClaim);
            if (claim != null && !claim.won()) {
                if (claim.recorded() == null) {
                    // 与回灌同口径：claim 丢失 / 写门拒绝没有真实 decided guard ⇒ 明确不可用，
                    // 不能以 DUPLICATE 掩盖；pending 与 guard 均不变。
                    log.warn("dismiss refused: conversation claim lost or write gate rejected runId={} toolCallId={}",
                            runId, pending.getToolCallId());
                    throw new AiStateUnavailableException("conversation claim lost before decision write runId="
                            + runId);
                }
                decidedStatus = statusOfDecision(claim.recorded());
                routed = convergeOnDecided(runId, pending.getToolCallId(), claim.recorded(), sessionClaim);
            } else {
                synchronized (submitLockFor(runId)) {
                    if (claim == null) {
                        this.store.putPending(runId, pending, sessionClaim);
                    }
                    this.registry.of(runId).frontendToolResult(pending, text);
                }
                // 与回灌同一口径：锁外发、按 ai:observed 仲裁、次序在结局帧与唤醒之后、续跑派发之前
                if (canPublishRequestsAheadOfLoop()) {
                    settleParkedToolCall(runId, pending, text);
                }
                routed = new Submission(Outcome.ACCEPTED, pending, false, null, ResumeTrigger.notApplicable());
            }
        } finally {
            // 恰一次释放；释放后才允许 continuation —— 续跑入口自己重新取 claim。
            releaseDecisionClaim(runId, sessionClaim);
        }
        continueForRecoverableFrontendOutcome(runId, pending.getToolCallId(), decidedStatus);
        log.info("frontend tool cancelled by user [contract=frontend tool cancelled by user] runId={} toolCallId={} name={}", runId, pending.getToolCallId(), pending.getName());
        return routed;
    }

    /**
     * 已持久化且需模型消费的前端结局必须有 continuation owner：claim 释放后幂等触发恢复入口。
     * 只在持久化结局尚未被认领（continuationId 为空或已 stale）时补触发；已消费/已 PARKED 的旧结果
     * 直接 DUPLICATE，不再进入模型。无 coordinator、终态或 RUNNING 时由入口自身安全收敛。
     */
    private void continueForRecoverableFrontendOutcome(String runId, String toolCallId, String decidedStatus) {
        if (!Strings.CS.equals(PendingToolCall.FRONTEND_RESULT, decidedStatus)
                && !Strings.CS.equals(PendingToolCall.FRONTEND_CANCELLED, decidedStatus)) {
            return;
        }
        PendingToolCall persisted;
        try {
            persisted = this.store.pendingRaw(runId, toolCallId);
        } catch (RuntimeException ex) {
            log.warn("frontend continuation claim check failed runId={} toolCallId={}", runId, toolCallId, ex);
            return;
        }
        if (persisted == null
                || !persisted.isContinuationClaimable(System.currentTimeMillis(), RunStore.CONTINUATION_STALE_MS)) {
            log.info("frontend continuation already claimed; duplicate does not re-drive runId={} toolCallId={}",
                    runId, toolCallId);
            return;
        }
        continueViaRecovery(runId, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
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
     * （{@code RecoveryCoordinator} 重建历史 → 该条目走"复用结果"分支）。那条分支是重挂/重试的公共通道，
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
     * <h2>为什么<b>不</b>用 {@code woke} 判发不发（独立复审 I-1 / I-2）</h2>
     * {@code woke} 是<b>本进程</b>有没有等待方，而"这条调用会不会被别处结算"是<b>跨实例</b>事实：
     * <ul>
     * <li>I-1：源实例把整批请求帧前移公布后仍在跑前序后端工具；回灌落到另一个实例
     * （那边 {@code woke=false}）发了一行，源实例随后走到该卡又发一行 ⇒ 两条 end；</li>
     * <li>I-2：整批 {@code arm} 预登记让"先答第二张卡"命中（{@code woke=true}）因而本侧不发；
     * 随后循环在第一张卡处 park，该卡已唤醒但尚无人 await。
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
                    && Strings.CS.equals(PendingToolCall.CANCELLED, pending.getStatus())) {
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
        return Strings.CS.equals(PendingToolCall.KIND_CONFIRM, kind) || Strings.CS.equals(PendingToolCall.KIND_FRONTEND, kind);
    }

    /**
     * 外部输入到达后的唯一 continuation 入口：快照 {@code SUSPENDED} 时异步调用
     * {@link RecoveryCoordinator#executeContinuation}；{@code RUNNING} 时只<b>deferred</b>（保留待触发），
     * 由当前驱动 cleanup/claim 释放后的完成回调按最新权威状态排空；终态直接清理。
     *
     * <h2>前置判据（缺一不触发）</h2>
     * <ol>
     * <li>{@link RecoveryCoordinator} 已装配（未装配/降级时跳过）；</li>
     * <li>快照存在且有 {@code sessionId}；</li>
     * <li>快照 owner（tenant/user）可用；</li>
     * <li>快照状态：{@code SUSPENDED} 立即派发；{@code RUNNING} 保留待触发；终态清理。</li>
     * </ol>
     *
     * <p><b>触发点是异步的（A9）</b>：动作交给 {@link #resumeTriggerExecutor}（轻量池，
     * 容量与拒绝策略见 {@code AiProperties.Resume}），HTTP 线程<b>立即返回</b>；
     * 池饱和时抛 {@code RejectedExecutionException}，按 {@code POOL_REJECTED} 进入有界重试
     * （最多 3 次，含首次），不向调用方报错（外部输入本身已经落库成功）。
     * {@link RunStore#claimExecution} 的原子认领仍是"工具恰好一次"的最终兜底。
     *
     * <p>{@code executeContinuation} 受理成功返回 {@code DISPATCHED}；真实
     * {@code CONTINUED}/{@code PARKED}/{@code UNAVAILABLE} 由 {@link RecoveryCoordinator.DriveCompletionListener}
     * 在 drive 完成且 claim 释放后回调，本类据此清理/保留触发。
     */
    void continueViaRecovery(String runId, RecoveryCoordinator.ContinuationCause cause) {
        recoverContinuation(runId, cause, null);
    }

    /**
     * 扫描器/外部输入共用的 continuation 接入口：HTTP/超时普通路径传 {@code preferredDispatchId=null}
     * 生成新代次；扫描器跨进程 repair 传持久 {@code continuationDrivenId} 以复用原 dispatchId。
     * repair 资格完全由 coordinator 从 pending 的 started/driven/consumed 事实派生。
     */
    public void recoverContinuation(String runId, RecoveryCoordinator.ContinuationCause cause,
                                    @Nullable String preferredDispatchId) {
        RecoveryCoordinator coordinator = this.recoveryCoordinator;
        if (coordinator == null) {
            log.info("recovery continuation skipped (coordinator not wired) runId={} cause={}", runId, cause);
            return;
        }
        coordinator.setDriveCompletionListener(this::onDriveCompleted);
        String preferred = StringUtils.isBlank(preferredDispatchId) ? null : preferredDispatchId;
        DispatchPlan plan;
        synchronized (submitLockFor(runId)) {
            RunSnapshot snapshot = this.store.get(runId);
            if (snapshot == null || StringUtils.isBlank(snapshot.getSessionId())) {
                log.warn("recovery continuation skipped (snapshot/sessionId unavailable) runId={} cause={}",
                        runId, cause);
                return;
            }
            String conversationId = snapshot.getSessionId();
            TenantUser identity;
            try {
                identity = new TenantUser(snapshot.getTenantId(), snapshot.getUserId());
            } catch (IllegalArgumentException ex) {
                log.warn("recovery continuation skipped (snapshot owner unusable) runId={} cause={}",
                        runId, cause, ex);
                return;
            }
            String retryKey = LocalRunKey.of(snapshot.getTenantId(), snapshot.getUserId(), runId);
            if (Strings.CS.equals(RunSnapshot.RUNNING, snapshot.getStatus())) {
                // 当前驱动仍持有 claim：只保留待触发，不排任何定时重查；由完成回调在 cleanup 后排空。
                this.pendingContinuations.put(retryKey,
                        new PendingContinuation(conversationId, identity, cause, null, preferred));
                log.info("recovery continuation deferred while RUNNING runId={} cause={}", runId, cause);
                return;
            }
            if (!Strings.CS.equals(RunSnapshot.SUSPENDED, snapshot.getStatus())) {
                dropTerminalContinuation(retryKey, runId, cause, snapshot);
                return;
            }
            PendingContinuation pending = this.pendingContinuations.remove(retryKey);
            AtomicInteger attempts = this.dispatchRetries.computeIfAbsent(retryKey, ignored -> new AtomicInteger());
            plan = installDispatchLocked(coordinator, conversationId, runId, cause, identity, attempts, retryKey,
                    pending, preferred);
        }
        if (plan != null) {
            submitDispatch(plan);
        }
    }

    private void dropTerminalContinuation(String retryKey, String runId, RecoveryCoordinator.ContinuationCause cause,
                                          RunSnapshot snapshot) {
        this.pendingContinuations.remove(retryKey);
        if (!this.inflightContinuations.containsKey(retryKey)) {
            this.dispatchRetries.remove(retryKey);
            this.latestDispatchIds.remove(retryKey);
        }
        log.info("recovery continuation settled/dropped (terminal snapshot) runId={} cause={} status={}",
                runId, cause, snapshot.getStatus());
    }

    /**
     * 真实驱动完成回调（claim 已释放、上下文已清理）：按完整身份 key + 本次 dispatchId 收口。
     *
     * <p>“校验/移除 inflight → settle → pending 排空 → 新 dispatch 安装”整段与
     * {@link #installDispatchLocked} 的安装共用同一把 run 条带锁（{@link #submitLockFor(String)}），
     * 旧代次不能与新一代交错改写预算/pending；锁内只做状态迁移，真正的
     * {@code executeContinuation} 在锁外执行（不得持锁跑完整模型）。
     */
    void onDriveCompleted(String conversationId, String runId, Long tenantId, Long userId,
                          RecoveryCoordinator.ContinuationCause cause, String dispatchId, String outcome) {
        if (tenantId == null || userId == null || StringUtils.isAnyBlank(runId, dispatchId)) {
            log.warn("recovery continuation completion ignored (incomplete identity/dispatch) conversationId={} "
                    + "runId={}", conversationId, runId);
            return;
        }
        TenantUser identity;
        try {
            identity = new TenantUser(tenantId, userId);
        } catch (IllegalArgumentException ex) {
            log.warn("recovery continuation completion ignored (owner unusable) conversationId={} runId={}",
                    conversationId, runId, ex);
            return;
        }
        String retryKey = LocalRunKey.of(identity, runId);
        ContinuationAction action;
        synchronized (submitLockFor(runId)) {
            InflightContinuation expected = this.inflightContinuations.get(retryKey);
            if (expected == null || !Strings.CS.equals(expected.dispatchId(), dispatchId)
                    || !Objects.equals(expected.cause(), cause)) {
                log.warn("recovery continuation completion ignored (stale or foreign dispatch) conversationId={} "
                        + "runId={} dispatchId={}", conversationId, runId, dispatchId);
                return;
            }
            if (!isLatestGeneration(retryKey, dispatchId)) {
                log.warn("recovery continuation completion ignored (superseded generation) conversationId={} "
                        + "runId={} dispatchId={}", conversationId, runId, dispatchId);
                return;
            }
            if (!this.inflightContinuations.remove(retryKey, expected)) {
                log.warn("recovery continuation completion lost race conversationId={} runId={} dispatchId={}",
                        conversationId, runId, dispatchId);
                return;
            }
            action = settleDriveCompletionLocked(expected, retryKey, runId, outcome);
        }
        runAction(action);
    }

    /**
     * 锁内的完成收口：UNKNOWN（UNAVAILABLE）保留原 dispatchId 与预算并做有界重试（只补写不 drive）；
     * REPAIRED 成功后清 pending/latest/attempts；其余结局预算清理、pending 保留/排空、下一代的安装。
     */
    private ContinuationAction settleDriveCompletionLocked(InflightContinuation expected, String retryKey,
                                                           String runId, String outcome) {
        String conversationId = expected.conversationId();
        TenantUser identity = expected.identity();
        RecoveryCoordinator.ContinuationCause cause = expected.cause();
        if (isDeferredContinuationOutcome(outcome)) {
            if (identity != null) {
                this.pendingContinuations.put(retryKey,
                        new PendingContinuation(conversationId, identity, cause, outcome, null));
            }
            log.info("recovery continuation drive deferred outcome={} conversationId={} runId={} cause={} "
                            + "(trigger retained; re-dispatched on next external trigger, not polled)", outcome,
                    conversationId, runId, cause);
            return ContinuationAction.NONE;
        }
        if (Strings.CS.equals("REPAIRED", outcome)) {
            return settleDriveRepairedLocked(expected, retryKey, conversationId, runId, cause);
        }
        if (isUnavailableContinuationOutcome(outcome)) {
            return settleDriveUnavailableLocked(expected, retryKey, conversationId, runId, cause, outcome);
        }
        this.dispatchRetries.remove(retryKey, expected.attempts());
        log.info("recovery continuation real drive settled outcome={} conversationId={} runId={} cause={}",
                outcome, conversationId, runId, cause);
        RunSnapshot latest = this.store.get(runId);
        if (latest == null || RunSnapshot.isTerminal(latest.getStatus())) {
            this.pendingContinuations.remove(retryKey);
            this.dispatchRetries.remove(retryKey, expected.attempts());
            this.latestDispatchIds.remove(retryKey, expected.dispatchId());
            return ContinuationAction.NONE;
        }
        if (!Strings.CS.equals(RunSnapshot.SUSPENDED, latest.getStatus())) {
            return ContinuationAction.NONE;
        }
        PendingContinuation pending = this.pendingContinuations.remove(retryKey);
        if (pending == null || this.recoveryCoordinator == null) {
            return ContinuationAction.NONE;
        }
        AtomicInteger attempts = this.dispatchRetries.computeIfAbsent(retryKey, ignored -> new AtomicInteger());
        DispatchPlan next = installDispatchLocked(this.recoveryCoordinator, pending.conversationId(), runId,
                pending.cause(), pending.identity(), attempts, retryKey, pending, null);
        return new ContinuationAction(next, null);
    }

    /**
     * 补写成功（REPAIRED）：只收口已补写的旧代次事实，不再增加模型调用。完成时必须复核权威 run 与
     * 补写期间到达的新 pending：新触发仍 SUSPENDED 时保留并按新代次、新 attempts 周期安装后续 dispatch；
     * run 仍 RUNNING 时恢复 pending 不丢失；只有无后续触发或权威终态才清理。
     */
    private ContinuationAction settleDriveRepairedLocked(InflightContinuation expected, String retryKey,
                                                         String conversationId, String runId,
                                                         RecoveryCoordinator.ContinuationCause cause) {
        PendingContinuation pending = this.pendingContinuations.get(retryKey);
        if (pending == null) {
            this.latestDispatchIds.remove(retryKey, expected.dispatchId());
            this.dispatchRetries.remove(retryKey, expected.attempts());
            log.info("recovery continuation repaired workspace conversationId={} runId={} cause={} "
                    + "dispatchId={} pending=false", conversationId, runId, cause, expected.dispatchId());
            return ContinuationAction.NONE;
        }
        RunSnapshot latest;
        try {
            latest = this.store.get(runId);
        } catch (RuntimeException ex) {
            log.warn("recovery continuation repaired run re-read failed conversationId={} runId={} "
                    + "(pending retained)", conversationId, runId, ex);
            return ContinuationAction.NONE;
        }
        this.latestDispatchIds.remove(retryKey, expected.dispatchId());
        this.dispatchRetries.remove(retryKey, expected.attempts());
        log.info("recovery continuation repaired workspace conversationId={} runId={} cause={} "
                        + "dispatchId={} pending=true status={}", conversationId, runId, cause, expected.dispatchId(),
                latest == null ? null : latest.getStatus());
        if (latest == null || RunSnapshot.isTerminal(latest.getStatus())) {
            this.pendingContinuations.remove(retryKey);
            return ContinuationAction.NONE;
        }
        if (!Strings.CS.equals(RunSnapshot.SUSPENDED, latest.getStatus())
                || this.recoveryCoordinator == null) {
            return ContinuationAction.NONE;
        }
        this.pendingContinuations.remove(retryKey);
        AtomicInteger attempts = this.dispatchRetries.computeIfAbsent(retryKey, ignored -> new AtomicInteger());
        DispatchPlan next = installDispatchLocked(this.recoveryCoordinator, pending.conversationId(), runId,
                pending.cause(), pending.identity(), attempts, retryKey, pending, null);
        if (next == null) {
            return ContinuationAction.NONE;
        }
        return new ContinuationAction(next, null);
    }

    /**
     * UNKNOWN（UNAVAILABLE）：保留原 dispatchId 与预算，安排有界重试继续只补写；不按 settled 清理。
     */
    private ContinuationAction settleDriveUnavailableLocked(InflightContinuation expected, String retryKey,
                                                            String conversationId, String runId,
                                                            RecoveryCoordinator.ContinuationCause cause,
                                                            String outcome) {
        TenantUser identity = expected.identity();
        if (identity != null) {
            this.pendingContinuations.put(retryKey, new PendingContinuation(conversationId, identity, cause,
                    outcome, expected.dispatchId()));
        }
        log.warn("recovery continuation real drive ended {} conversationId={} runId={} cause={} "
                        + "(unknown retained; bounded retry reuses dispatchId={})", outcome, conversationId, runId,
                cause, expected.dispatchId());
        return new ContinuationAction(null, new RetryPlan(this.recoveryCoordinator, conversationId, runId,
                cause, identity, expected.attempts(), retryKey, expected.dispatchId(), outcome,
                expected.attempts().get()));
    }

    /**
     * 一次已安装派发的执行计划。安装（inflight + latest dispatchId + attempts 递增）在 run 条带锁内完成；
     * {@code executeContinuation} 在锁外执行，避免持锁跑完整模型。
     */
    private record DispatchPlan(RecoveryCoordinator coordinator, String conversationId, String runId,
                                RecoveryCoordinator.ContinuationCause cause, TenantUser identity,
                                AtomicInteger attempts, String retryKey, InflightContinuation info, int attempt) {
    }

    /**
     * 一次有界重试计划：dispatchId 固定为本周期代次，执行前必须复核仍是最新代次。
     */
    private record RetryPlan(RecoveryCoordinator coordinator, String conversationId, String runId,
                             RecoveryCoordinator.ContinuationCause cause, TenantUser identity,
                             AtomicInteger attempts, String retryKey, String dispatchId, String outcome,
                             int attempt) {
    }

    private record ContinuationAction(DispatchPlan dispatch, RetryPlan retry) {

        private static final ContinuationAction NONE = new ContinuationAction(null, null);

    }

    /**
     * 在 run 条带锁内安装新一代 dispatch：inflight 与 latestDispatchId 同一步推进；
     * 已有 inflight 时只保留待触发（不覆盖、不虚增 attempts）。
     */
    private DispatchPlan installDispatchLocked(RecoveryCoordinator coordinator, String conversationId, String runId,
                                               RecoveryCoordinator.ContinuationCause cause, TenantUser identity,
                                               AtomicInteger attempts, String retryKey,
                                               PendingContinuation pending,
                                               @Nullable String preferredDispatchId) {
        String pendingDispatchId = pending == null ? null : pending.dispatchId();
        String preferred = StringUtils.isNotBlank(preferredDispatchId) ? preferredDispatchId : pendingDispatchId;
        String dispatchId = StringUtils.isBlank(preferred) ? UUID.randomUUID().toString()
                : preferred;
        InflightContinuation info = new InflightContinuation(conversationId, runId, identity, cause,
                dispatchId, attempts);
        InflightContinuation inFlight = this.inflightContinuations.putIfAbsent(retryKey, info);
        if (inFlight != null) {
            // 外层快照可能落后于真实驱动：已有 inflight 时不得覆盖它（否则原 dispatchId 回调失效）。
            // 本次输入只保留待触发，由当前驱动的完成回调在 cleanup 后按最新状态排空；不虚增 attempts。
            this.pendingContinuations.put(retryKey,
                    new PendingContinuation(conversationId, identity, cause,
                            pending == null ? null : pending.lastOutcome(), preferred));
            log.info("recovery continuation coalesced into in-flight dispatch runId={} cause={} dispatchId={} "
                    + "(no new dispatch; trigger retained)", runId, cause, inFlight.dispatchId());
            return null;
        }
        this.latestDispatchIds.put(retryKey, info.dispatchId());
        int attempt = attempts.incrementAndGet();
        return new DispatchPlan(coordinator, conversationId, runId, cause, identity, attempts, retryKey, info,
                attempt);
    }

    /**
     * 锁外提交执行：resumeTriggerExecutor 只承载“一次 Redis 调用 + 转投”，不跑模型本身；
     * 池拒绝按既有有界重试处理。
     */
    private void submitDispatch(DispatchPlan plan) {
        Executor executor = this.resumeTriggerExecutor;
        if (executor == null) {
            executeDispatch(plan);
            return;
        }
        try {
            executor.execute(() -> executeDispatch(plan));
        } catch (RejectedExecutionException ex) {
            completeDispatch(plan, null, "POOL_REJECTED", ex);
        }
    }

    private void executeDispatch(DispatchPlan plan) {
        RecoveryExecutionResult result;
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(plan.identity())) {
            result = plan.coordinator().executeContinuation(plan.conversationId(), plan.runId(), plan.cause(),
                    plan.info().dispatchId());
        } catch (RuntimeException ex) {
            completeDispatch(plan, null, "UNAVAILABLE", ex);
            return;
        }
        completeDispatch(plan, result, null, null);
    }

    /**
     * 结果收口：先复核本 dispatchId 仍是该 retryKey 的最新代次，再移除 inflight 并迁移状态。
     * 旧代次（外部新 dispatch 已接管）直接失效，不写 pending、不动预算。
     */
    private void completeDispatch(DispatchPlan plan, RecoveryExecutionResult result, String failureOutcome,
                                  RuntimeException failure) {
        ContinuationAction action;
        synchronized (submitLockFor(plan.runId())) {
            if (!isLatestGeneration(plan.retryKey(), plan.info().dispatchId())) {
                log.warn("recovery continuation outcome ignored (superseded generation) runId={} cause={} "
                        + "dispatchId={}", plan.runId(), plan.cause(), plan.info().dispatchId());
                return;
            }
            String outcome = failureOutcome != null ? failureOutcome
                    : result == null ? "UNAVAILABLE"
                    : StringUtils.defaultIfBlank(result.outcome(), "UNAVAILABLE");
            if (failure == null && Strings.CS.equals("DISPATCHED", outcome)) {
                log.info("recovery continuation dispatched runId={} cause={} attempt={}/{} (awaiting drive completion)",
                        plan.runId(), plan.cause(), plan.attempt(), MAX_CONTINUATION_ATTEMPTS);
                return;
            }
            if (failure != null) {
                log.warn("recovery continuation outcome={} runId={} cause={} attempt={}/{}", outcome,
                        plan.runId(), plan.cause(), plan.attempt(), MAX_CONTINUATION_ATTEMPTS, failure);
            }
            this.inflightContinuations.remove(plan.retryKey(), plan.info());
            action = settleOutcomeLocked(plan, outcome);
        }
        runAction(action);
    }

    private ContinuationAction settleOutcomeLocked(DispatchPlan plan, String outcome) {
        if (isDeferredContinuationOutcome(outcome)) {
            // 外层快照落后于真实驱动：内层未受理不是终局。保留 pending 与重试上下文，
            // 由当前真实驱动 cleanup 后的完成回调排空；不得定时轮询。
            this.pendingContinuations.put(plan.retryKey(),
                    new PendingContinuation(plan.conversationId(), plan.identity(), plan.cause(), outcome, null));
            log.info("recovery continuation deferred outcome={} runId={} cause={} attempt={}/{} "
                            + "(driver still running; completion callback drains)", outcome, plan.runId(),
                    plan.cause(), plan.attempt(), MAX_CONTINUATION_ATTEMPTS);
            return ContinuationAction.NONE;
        }
        if (isRetryableContinuationOutcome(outcome)) {
            String pendingDispatchId = isUnknownContinuationOutcome(outcome) ? plan.info().dispatchId() : null;
            this.pendingContinuations.put(plan.retryKey(), new PendingContinuation(plan.conversationId(),
                    plan.identity(), plan.cause(), outcome, pendingDispatchId));
            log.warn("recovery continuation outcome={} runId={} cause={} attempt={}/{} (bounded retry)",
                    outcome, plan.runId(), plan.cause(), plan.attempt(), MAX_CONTINUATION_ATTEMPTS);
            return new ContinuationAction(null, new RetryPlan(plan.coordinator(), plan.conversationId(),
                    plan.runId(), plan.cause(), plan.identity(), plan.attempts(), plan.retryKey(),
                    plan.info().dispatchId(), outcome, plan.attempt()));
        }
        this.dispatchRetries.remove(plan.retryKey(), plan.attempts());
        this.pendingContinuations.remove(plan.retryKey());
        this.latestDispatchIds.remove(plan.retryKey(), plan.info().dispatchId());
        log.info("recovery continuation settled outcome={} runId={} cause={} attempt={}/{}",
                outcome, plan.runId(), plan.cause(), plan.attempt(), MAX_CONTINUATION_ATTEMPTS);
        return ContinuationAction.NONE;
    }

    private void runAction(ContinuationAction action) {
        if (action == null) {
            return;
        }
        if (action.retry() != null) {
            scheduleContinuationRetry(action.retry());
        }
        if (action.dispatch() != null) {
            submitDispatch(action.dispatch());
        }
    }

    private boolean isLatestGeneration(String retryKey, String dispatchId) {
        return Strings.CS.equals(this.latestDispatchIds.get(retryKey), dispatchId);
    }

    /**
     * 定时重试：只承载本周期 dispatchId；执行前在 run 条带锁内复核
     * “仍是最新代次 + 没有新 inflight + pending 确实仍要求重试”，否则旧任务直接失效。
     */
    private void runScheduledRetry(RetryPlan plan) {
        DispatchPlan next;
        synchronized (submitLockFor(plan.runId())) {
            if (!isLatestGeneration(plan.retryKey(), plan.dispatchId())) {
                log.info("recovery continuation retry invalidated by newer dispatch runId={} cause={} dispatchId={}",
                        plan.runId(), plan.cause(), plan.dispatchId());
                return;
            }
            if (this.inflightContinuations.containsKey(plan.retryKey())) {
                log.info("recovery continuation retry coalesced with in-flight dispatch runId={} cause={}",
                        plan.runId(), plan.cause());
                return;
            }
            PendingContinuation pending = this.pendingContinuations.get(plan.retryKey());
            if (pending == null || !isRetryableContinuationOutcome(pending.lastOutcome())) {
                log.info("recovery continuation retry no longer needed runId={} cause={} dispatchId={}",
                        plan.runId(), plan.cause(), plan.dispatchId());
                return;
            }
            this.pendingContinuations.remove(plan.retryKey());
            // plan.dispatchId() 只做上一代 fence；实际安装必须取 pending.dispatchId()：
            // UNKNOWN 复用原 dispatchId，CLAIM_HELD/POOL_REJECTED 的 null 生成新 UUID。
            next = installDispatchLocked(plan.coordinator(), pending.conversationId(), plan.runId(),
                    pending.cause(), pending.identity(), plan.attempts(), plan.retryKey(), pending, null);
        }
        if (next != null) {
            submitDispatch(next);
        }
    }

    private void scheduleContinuationRetry(RetryPlan plan) {
        if (plan.attempt() >= MAX_CONTINUATION_ATTEMPTS) {
            synchronized (submitLockFor(plan.runId())) {
                if (!isLatestGeneration(plan.retryKey(), plan.dispatchId())) {
                    log.info("recovery continuation exhausted plan superseded by newer dispatch runId={} cause={} "
                                    + "dispatchId={} (no budget cleanup)", plan.runId(), plan.cause(),
                            plan.dispatchId());
                    return;
                }
                this.dispatchRetries.remove(plan.retryKey(), plan.attempts());
                this.latestDispatchIds.remove(plan.retryKey(), plan.dispatchId());
            }
            log.warn("recovery continuation exhausted outcome={} runId={} cause={} attempts={} (unknown结局, no fake success)",
                    plan.outcome(), plan.runId(), plan.cause(), plan.attempt());
            return;
        }
        try {
            this.retryScheduler.schedule(() -> runScheduledRetry(plan), dispatchRetryDelay(plan.attempt()));
        } catch (RuntimeException ex) {
            synchronized (submitLockFor(plan.runId())) {
                if (!isLatestGeneration(plan.retryKey(), plan.dispatchId())) {
                    log.warn("recovery continuation retry scheduling failed for superseded plan runId={} cause={} "
                                    + "attempt={}/{} (newer dispatch kept; no budget cleanup)", plan.runId(),
                            plan.cause(), plan.attempt(), MAX_CONTINUATION_ATTEMPTS, ex);
                    return;
                }
                this.dispatchRetries.remove(plan.retryKey(), plan.attempts());
            }
            log.warn("recovery continuation retry scheduling failed outcome={} runId={} cause={} attempt={}/{}",
                    plan.outcome(), plan.runId(), plan.cause(), plan.attempt(), MAX_CONTINUATION_ATTEMPTS, ex);
        }
    }

    private static boolean isRetryableContinuationOutcome(String outcome) {
        return Strings.CS.equals("CLAIM_HELD", outcome) || Strings.CS.equals("UNAVAILABLE", outcome)
                || Strings.CS.equals("CONSUME_UNAVAILABLE", outcome)
                || Strings.CS.equals("POOL_REJECTED", outcome);
    }

    private static boolean isUnavailableContinuationOutcome(String outcome) {
        return Strings.CS.equals("UNAVAILABLE", outcome) || Strings.CS.equals("CONSUME_UNAVAILABLE", outcome);
    }

    private static boolean isUnknownContinuationOutcome(String outcome) {
        return isUnavailableContinuationOutcome(outcome);
    }

    /**
     * 内层/驱动报告“仍在跑”：不是终局，保留触发与重试上下文，由当前真实驱动 cleanup 后回调排空。
     */
    private static boolean isDeferredContinuationOutcome(String outcome) {
        return Strings.CS.equals("RUNNING", outcome) || Strings.CS.equals("NOT_SUSPENDED", outcome);
    }

    /**
     * 轮终态的进程内清理（N5）：只清<b>当前身份</b>下本 run 的 continuation 状态条目。
     *
     * <p>清理面（键 = 身份 + runId）：
     * <ul>
     * <li>{@link #dispatchRetries}：删除当前身份的派发重试计数；</li>
     * <li>{@link #pendingContinuations}：删除当前身份的待触发；</li>
     * <li>{@link #inflightContinuations}：删除当前身份的已受理驱动；</li>
     * <li>{@link #latestDispatchIds}：删除当前身份的最新代次标记。</li>
     * </ul>
     *
     * <p><b>幂等且边界刻意很窄</b>：未清理过/已清理/{@code runId=null} 都不报错；当前线程无身份时
     * 跳过并 WARN（不得按 runId 后缀误删其他身份的同名轮次）。只动这四类进程内表 —— <b>不碰</b>
     * 租约、Redis 帧册、挂起条目：终态权威事实仍是 Redis 那一份。
     *
     * <p>调用时机由终态收尾方决定，本类不做触发。
     */
    public void clearRunState(String runId) {
        if (StringUtils.isBlank(runId)) {
            return;
        }
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null) {
            log.warn("confirmation gate run state cleanup skipped (no identity) runId={}", runId);
            return;
        }
        String key = LocalRunKey.of(identity, runId);
        synchronized (submitLockFor(runId)) {
            this.dispatchRetries.remove(key);
            this.pendingContinuations.remove(key);
            this.inflightContinuations.remove(key);
            this.latestDispatchIds.remove(key);
        }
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
     * <p>定时线程没有请求身份，而快照/待决/租约的读口要求当前身份复核 —— "先读快照再建作用域"在定时线程上
     * 会直接失败（{@code get} 抛出异常），于是所有定时链对带身份的轮次静默失效。身份必须在
     * <b>还有身份的线程</b>（请求线程 / 驱动线程）上取。
     *
     * <p>取值顺序 = 记录身份优先（{@code store.get} 在当前身份作用域下按会话槽读并复核记录身份，命中即用记录里的
     * {@code tenantId/userId}）；快照<b>尚未建立</b>时退回提交线程的当前身份（那就是即将创建这条记录的
     * 身份）；快照存在但<b>无归属（0/0）</b>时返回 {@code null} —— 不沿用调用者身份（0/0 不得 adopt）。
     */
    private TenantUser recordIdentityNow(String runId) {
        TenantUser current = RequestContextUtils.currentOrNull();
        try {
            RunSnapshot snapshot = this.store.get(runId);
            if (snapshot != null) {
                return RunIdentityScope.isUsable(snapshot.getTenantId(), snapshot.getUserId())
                        ? new TenantUser(snapshot.getTenantId(), snapshot.getUserId()) : null;
            }
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("confirm-record-identity-read")) {
                log.warn("could not read snapshot while capturing turn identity (falling back to submitter thread identity) runId={}", runId, ex);
            }
        }
        return current;
    }

}
