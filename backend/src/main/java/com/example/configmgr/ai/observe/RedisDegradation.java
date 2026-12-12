package com.example.configmgr.ai.observe;

import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Redis 降级事件的<b>统一计数面</b>（Cluster / 5.0 可观测批）。
 *
 * <p>背景：S7 报告把 31 处 catch 按"异常被翻译成什么"分级，A 级六处会把"读不出来"翻译成
 * 空/0/null —— 语义上等于"没有数据"。这些降级不能都抛异常（挂起重连、唤醒补帧、看门狗节拍
 * 都不能被一次抖动打断），但也不能只有一行日志：日志会被轮询节拍刷掉，且无法按事件聚合。
 *
 * <p>本类只做两件事：<b>按事件名累加次数</b>与记录最近一次发生时刻。进程内口径（多实例各一份，
 * 与 {@code /health.security} 同姿态）；不引 Micrometer / OTel 等新依赖，也不改变任何调用路径的
 * 返回值 —— 它只让"降级发生了"变成可读、可断言、可进 {@code /health} 的事实。
 *
 * <p>为什么是静态表而不是 Spring Bean：五个调用点分布在 {@code RunStore} /
 * {@code RedisFrameStore} / {@code CancellationRegistry}，其中多个类在单测里直接
 * {@code new} 出来；注入一个新依赖会改动大量既有构造器与用例。静态表保持构造面不变，
 * 用例按"事件前后的增量"断言，不依赖全局清零。
 */
public final class RedisDegradation {

    /**
     * A1：{@code ai:fence:run:<runId>} 读取失败（认领侧 fail-closed）。
     */
    public static final String A1_FENCE_READ = "a1.fence.read";

    /**
     * A3：事件日志 Stream 的 {@code XRANGE} 读取失败。
     */
    public static final String A3_FRAME_RANGE_READ = "a3.frameRange.read";

    /**
     * A4：事件日志 Stream 的末号探测（{@code XREVRANGE}）失败。
     */
    public static final String A4_FRAME_TAIL_READ = "a4.frameTail.read";

    /**
     * A5：取消标志读取失败（调用方据此判"未知"，不再折成"未取消"）。
     */
    public static final String A5_CANCEL_READ = "a5.cancel.read";

    /**
     * A5：取消状态回答为 UNKNOWN（含 5s 退避期未访问 Redis 的拍）。
     */
    public static final String A5_CANCEL_UNKNOWN = "a5.cancelUnknown";

    /**
     * A6：决策 guard（{@code ai:decided:<runId>}）读取失败（读侧 fail-closed）。
     */
    public static final String A6_DECISION_GUARD_READ = "a6.decisionGuard.read";

    /**
     * A6：待决条目本体（{@code ai:pending:<runId>}）读取失败（非抛读口降级为空/原始视图）。
     */
    public static final String A6_PENDING_READ = "a6.pending.read";

    /**
     * L-139：挂起期续期的某个键 {@code EXPIRE} 失败（逐键 try，其余键照常续期）。
     */
    public static final String L139_RENEW_KEY = "l139.renewKey";

    /**
     * L-139：连接类失败后提前收手，本面剩余键<b>未尝试</b>续期（不再逐个等超时）。
     */
    public static final String L139_RENEW_NOT_ATTEMPTED = "l139.renewNotAttempted";

    /**
     * C1：事件日志的<b>字节预算</b>把有效窗口收窄到条数窗口以下（正常治理，代价 = 回放深度变小）。
     *
     * <p>语义是"窗口被收窄"，<b>不是</b>"发生了裁剪"：本事件每个 run <b>最多记一次</b>（与首条
     * WARN 同点），因为收窄是轮级事实、不是逐帧事实。真正的裁剪由
     * {@link #C1_STREAM_TRIMMED} 按<b>实际 XTRIM 次数</b>计数。运维据 {@code /api/ai/health}
     * 的 {@code redis.degradations} 判断是否要调 {@code app.ai.stream.byte-budget}。
     */
    public static final String C1_STREAM_BYTE_CAP = "c1.streamByteCap";

    /**
     * C1：事件日志<b>真实发生了裁剪</b>（脚本确认幸存首条被推高 = {@code ai:xtrim} 低水位前移）。
     *
     * <p>只有本次落档确实执行了 {@code XTRIM} 才计一次；未裁剪的落档（含 delta 尾部、窗口被
     * 预算收窄但流未超窗口）一律不计。与 {@link #C1_STREAM_BYTE_CAP} 的分工：
     * 前者回答"容量治理是否在起作用"，本事件回答"是否真的丢了可回放区间"。
     */
    public static final String C1_STREAM_TRIMMED = "c1.streamTrimmed";

    /**
     * C1：预算连下限窗口（{@code RedisFrameStore#MIN_WINDOW}）都撑不住 —— 保守界不可兑现，显式可见。
     */
    public static final String C1_STREAM_BYTE_FLOOR = "c1.streamByteFloor";

    /**
     * C1：回放的 {@code afterSeq} 早于幸存窗口（本次回放跳过了一段），不得伪装成"没有新帧"。
     */
    public static final String C1_STREAM_REPLAY_GAP = "c1.streamReplayGap";

    /**
     * A7：<b>原子落档失败</b>（一次出帧的"定号 + 归档"脚本连续重试后仍未归档 ⇒ 该帧不交付）。
     *
     * <p>为什么要单独计：事件日志是跨实例顺序的唯一事实源，一帧没进去就<b>谁也不会再看到它</b>
     * （重挂回放也补不回来）。只有 WARN 时，"整轮帧都没落档"会被轮询日志刷掉；
     * 计数按<b>帧</b>累加（事件粒度），日志按<b>轮</b>节流（避免抖动期刷屏）。
     */
    public static final String A7_FRAME_APPEND = "a7.frameAppend";

    /**
     * C1：{@code ai:runs} 索引惰性清理失败（快照键探测/成员剔除），本轮跳过、下一拍重试。
     */
    public static final String C1_RUN_INDEX_PRUNE = "c1.runIndexPrune";

    /**
     * W1：会话记忆<b>写回</b>失败（按轮合并写 {@code RunUpsertChatMemoryRepository#upsertRun}、
     * {@code saveAll} 或 {@code ChatMemory} 通道）。
     *
     * <p>此前只有 WARN：刷新后可能丢掉本轮历史，属于必须可观测的降级。一次失败的写只计一次
     * （不重试、不改变写协议）；WARN 原文保留（带 stage 与 sessionId）。
     */
    public static final String W1_MEMORY_WRITE = "w1.memoryWrite";

    /**
     * O1：结算观测位（{@code ai:observed:<tenantId>:<userId>:<runId>}）抢位失败 ⇒ fail-open（本条结算不仲裁、照发）。
     *
     * <p>为什么必须可观测：fail-open 是"宁可极小概率双记"的取舍，静默发生时跨实例"恰好一条
     * {@code tool_call_end}"整体失效而日志/健康面全无信号（独立复审 task-2-rereview1 R-C-1/R-I-4
     * 的现场就是"每次抢位都抛、每次都被吞"）。一次失败的抢位计一次；不改变返回语义。
     */
    public static final String O1_OBSERVATION_CLAIM = "o1.observationClaim";

    private static final String[] KNOWN = {A1_FENCE_READ, A3_FRAME_RANGE_READ, A4_FRAME_TAIL_READ, A5_CANCEL_READ,
            A5_CANCEL_UNKNOWN, A6_DECISION_GUARD_READ, A6_PENDING_READ, A7_FRAME_APPEND, L139_RENEW_KEY,
            L139_RENEW_NOT_ATTEMPTED,
            C1_STREAM_BYTE_CAP, C1_STREAM_TRIMMED, C1_STREAM_BYTE_FLOOR, C1_STREAM_REPLAY_GAP, C1_RUN_INDEX_PRUNE, W1_MEMORY_WRITE,
            O1_OBSERVATION_CLAIM};

    private static final Map<String, Counter> COUNTERS = new ConcurrentHashMap<>();

    static {
        for (String event : KNOWN) {
            COUNTERS.put(event, new Counter());
        }
    }

    private RedisDegradation() {
    }

    /**
     * 记一次降级（无异常对象；用于"已知失败但只关心次数"的路径）。
     */
    public static void record(String event) {
        counter(event).increment();
    }

    /**
     * 记一次降级并带异常（异常只用于触发计数；不保存异常对象，避免持有栈/连接）。
     */
    public static void record(String event, Throwable ex) {
        record(event);
    }

    /**
     * 某事件的累计次数（未知事件名返回 0）。
     */
    public static long count(String event) {
        Counter counter = COUNTERS.get(event);
        return ObjectUtils.getIfNull(counter, Counter::new).count.get();
    }

    /**
     * 快照：按登记顺序给出每个事件（固定键集 ⇒ "从未降级"与"没接线"可区分）。
     */
    public static Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String event : KNOWN) {
            Counter counter = COUNTERS.get(event);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("count", counter.count.get());
            item.put("lastAtMs", counter.lastAtMs.get());
            out.put(event, item);
        }
        return out;
    }

    private static Counter counter(String event) {
        if (StringUtils.isBlank(event)) {
            throw new IllegalArgumentException("Degradation event name must not be blank");
        }
        return COUNTERS.computeIfAbsent(event, key -> new Counter());
    }

    private static final class Counter {

        private final AtomicLong count = new AtomicLong();

        private final AtomicLong lastAtMs = new AtomicLong();

        private void increment() {
            this.lastAtMs.set(System.currentTimeMillis());
            this.count.incrementAndGet();
        }

    }

}
