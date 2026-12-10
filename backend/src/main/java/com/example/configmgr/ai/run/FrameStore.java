package com.example.configmgr.ai.run;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * 轮次事件日志的抽象：取号、原子落档、按号回读、末号与终态释放。
 *
 * <p>生产装配只有一个实现——{@link RedisFrameStore}（Redis Stream + {@code INCR ai:seq:<runId>}），
 * <b>单实例与多实例完全同一实现</b>（不引内存环，消灭"单机走内存、集群走 Redis"的分支）。
 *
 * <h2>为什么取号与落档分开</h2>
 * 帧的单帧字节上限判定口径是<b>整帧 JSON 含 {@code seq}</b> 的 UTF-8 字节数，
 * 而截断必须发生在<b>落档之前</b>（否则事件日志里躺着未截断帧，回放与实时流分叉）。
 * 于是出帧路径固定为「取号 → 注入 {@code seq} → 截断/序列化 → 落档」，
 * 取号与落档因此必须是两个可分别调用的步骤（合成一个返回 seq 的单方法会把落档提前到截断之前）。
 *
 * <p><b>号与归档必须同一拍</b>——两步式"先取号、落档被越过就改高号"的窗口已取消：
 * 生产实现 {@link RedisFrameStore#appendAndAllocateSeq} 用<b>一次 Redis 脚本</b>完成
 * 「最终号判定 → 追加 {@code <seq>-0} → TTL → 幂等标记」，于是
 * <b>分配序 == 归档序 == 交付序</b>，且 {@code AppendResult.seq} 恒等于 Stream entry ID 的毫秒段。
 * <b>不允许</b>再出现"未来落档一个更低号的新帧"：低号帧若已被表尾越过（{@link #append} 的显式号路径），
 * 它就不落档（只 WARN），而不是改号挤到表尾。
 *
 * <p><b>跳号是正常的</b>：{@code seq} 保证每轮唯一、单调、严格递增，但<b>不保证 +1 连续</b>
 * （降级重试、遗留墙钟 ID、失败后重试都会跳）。单实例无竞争时看起来是连续的，
 * <b>那只是单实例形态，不是跨实例保证</b>（conformance 里的连续性断言只覆盖单实例路径）。
 *
 * <p>出帧路径<b>必须</b>用 {@link #appendAndAllocateSeq} 的返回值（归档号 + 归档字节）做实时投递与唤醒：
 * 归档没成功（{@code seq <= 0}）就<b>不交付</b>、不推进游标、不发唤醒 —— 否则订阅者会看到一个
 * 永不进入归档的号，重挂/唤醒按号去重时会永久漏掉后续帧。
 *
 * <h2>心跳不入日志</h2>
 * {@code heartbeat} 帧不取业务号、不落档：{@link #append} 收到心跳帧是 no-op，
 * 调用方（{@link SseChatEmitter}）也不为它取号。
 *
 * <h2>序号语义</h2>
 * 业务帧 {@code seq} 自 1 起、单调、跨实例不重（Redis {@code INCR} 保证）；
 * 心跳有独立号空间（{@code heartbeatSeq}），与事件日志无关。
 */
public interface FrameStore {

    /**
     * 唤醒批量上限（每次 wake 最多补多少帧；正常远小于事件日志窗口）。
     */
    int WAKE_BATCH_LIMIT = 6000;

    /**
     * 取下一个业务序号（<b>只取号、不归档</b>）。
     *
     * <p>生产实现 = {@code INCR ai:seq:<runId>}（Redis 原子，跨实例不重不回退）；失败时降级为
     * 进程内单调计数（仅 WARN，不中断出帧 —— 韧性优先）。
     *
     * <p><b>本方法的结果不能当交付号</b>：它只回答"下一个可用号是几"，
     * 并不占住归档位次 —— 同一瞬间另一个实例可能已经用更高的号归档，本号便再也落不了档。
     * 出帧路径一律走 {@link #appendAndAllocateSeq}（号与归档同一拍，成功才交付）；
     * 本方法只服务诊断与非出帧调用方（出帧路径恒走 {@link #appendAndAllocateSeq}）。
     */
    long nextSeq(String runId);

    /**
     * 落档一帧（帧体已带 {@code seq}）。心跳帧 no-op。写失败只记日志，不抛出 ——
     * 外置是"更耐久"，不是"更正确"的前提。
     *
     * <p><b>不会改号</b>：帧体里的 {@code seq} 就是它被归档的号。若该号已被
     * 表尾越过（另一个实例已经用更高的号归档），本帧<b>不落档</b>（WARN + {@code skipped}）——
     * 改号会让"交付号 ≠ 归档号"，而挤到表尾会让归档序与分配序分叉。出帧路径必须改用
     * {@link #appendAndAllocateSeq}（它先定号再归档，因此永不被越过）。
     */
    void append(String runId, Map<String, Object> frame);

    /**
     * 落档负载工厂：为一帧产出<b>最终负载字节</b>（{@link #appendAndAllocateSeq(String, Map, PayloadFactory, long)}
     * 的回调，在最终落档号确定之后调用）。
     */
    @FunctionalInterface
    interface PayloadFactory {

        /**
         * @param frame 已把<b>最终号</b>写入 {@code seq} 的帧（实现可就地截断它，如
         *              {@link FrameSizeLimiter#apply(Map, com.fasterxml.jackson.databind.ObjectMapper, int)}）
         * @return 负载字节；{@code null} = 无法生成（该帧不落档）
         */
        byte[] payload(Map<String, Object> frame);
    }

    /**
     * 原子落档结局；冲突与终后拒写不是 Redis 故障，也不是新帧成功。
     */
    enum AppendOutcome {
        APPENDED,
        IDEMPOTENT,
        TERMINAL_IDEMPOTENT,
        TERMINAL_CONFLICT,
        TERMINAL_AFTER,
        SKIPPED,
        /**
         * <b>可选快照候选被明确拒绝/已回滚，且该帧确定未归档</b>（候选 stale、快照键类型非法、
         * 快照写入失败但 XADD 已被补偿删除）。调用方对<b>可选检查点</b>（delta）可以安全地用
         * 同一条出帧链重试普通落档；未知回包、回滚失败等无法证明未归档的形态<b>不得</b>映射到这里。
         */
        SNAPSHOT_REJECTED
    }

    /**
     * 一次落档的结果：实际落档号 + 落档的帧体原文（实时投递据此与归档同一份字节）。
     *
     * <p>{@code snapshotAccepted}：仅当<b>本次候选快照被脚本接受</b>（新写获胜）时为 {@code true}；
     * 幂等命中已有同/更高版本时为 {@code false}，调用方不得采纳候选，只能重新 hydrate。
     * {@code snapshotVersion}：脚本确认的权威快照版本（未涉及快照为 0）。
     */
    record AppendResult(long seq, byte[] payload, AppendOutcome outcome, boolean snapshotAccepted,
                        long snapshotVersion, boolean snapshotFailed) {

        public AppendResult(long seq, byte[] payload) {
            this(seq, payload, AppendOutcome.APPENDED, false, 0L, false);
        }

        public AppendResult(long seq, byte[] payload, AppendOutcome outcome) {
            this(seq, payload, outcome, false, 0L, false);
        }

        public AppendResult(long seq, byte[] payload, AppendOutcome outcome, boolean snapshotAccepted,
                            long snapshotVersion) {
            this(seq, payload, outcome, snapshotAccepted, snapshotVersion, false);
        }

        /**
         * 未落档（心跳 / 无号 / 写失败）。
         */
        public static AppendResult skipped() {
            return new AppendResult(0L, null, AppendOutcome.SKIPPED, false, 0L, false);
        }

        /**
         * 快照物化明确失败（未交付；调用方必须重置 hydrate 状态，下一帧从旧快照+尾部重建）。
         */
        public static AppendResult snapshotMaterializationFailed() {
            return new AppendResult(0L, null, AppendOutcome.SKIPPED, false, 0L, true);
        }
    }

    /**
     * <b>原子落档</b>：<b>最终序号分配与归档在同一次 Redis 脚本里完成</b>，
     * 于是"分配序 == 归档序 == 交付序"，不存在"先取低号、被越过后改高号"的窗口。
     *
     * <h2>为什么必须原子（两个缺陷）</h2>
     * <ol>
     * <li><b>交付号 ≠ 归档号</b>：两步式下 {@code INCR} 交出的号可能已被另一个实例的更高号越过，
     * 落档只能改号 —— 实时流用旧号、回放用新号，前端 {@code lastSeq} 与按号去重同时错位；</li>
     * <li><b>低号后到 = 永久缺帧</b>：读者游标越过某号之后，那一号若还能"后补"落档，所有已越过它的
     * 订阅者都收不到（唤醒补帧按游标取差量）；本口让"落档"严格按号递增发生，低号帧根本不会迟到。</li>
     * </ol>
     *
     * <p><b>号源只能是 Redis</b>：脚本内 {@code INCR}/{@code INCRBY} 是唯一发号口，
     * 不用 {@code IdGenerator}、不用数据库、不用实例本地计数（跨实例顺序不能由单进程自证）。
     *
     * <p><b>失败语义</b>：{@code seq <= 0} = 本次<b>没有归档</b>（Redis 不可用 / 末号不可读且无法证明唯一 /
     * 帧体无法安全嵌入号）。调用方<b>不得交付、不得推进游标、不得发唤醒</b>：
     * 没有归档号就没有可交付的顺序事实，退回"先发出去再说"会造出永不入档的号。
     * 降级是<b>可观测</b>的（WARN + {@link com.example.configmgr.ai.observe.RedisDegradation}），
     * 且<b>不得</b>在降级期间宣称多实例顺序成立。
     *
     * <p><b>负载与最终号同源</b>：实现在"号占位"下调用工厂（截断/序列化按最宽号算 ⇒ 最终字节只会更短），
     * 再把号替换进负载后归档；返回的 {@code payload} 即归档字节，实时投递原样使用。
     *
     * @param expectedEpoch 调用方实际持有的写权限 epoch；0 仅表示经快照证明的 lease-less 写入
     */
    AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
                                      long expectedEpoch);

    /**
     * 本实现是否<b>原子物化 UI 快照</b>（帧归档、{@code ai:uisnap}/{@code ai:uiver} 同脚本推进）。
     *
     * <p>这是显式能力声明，调用方不得再用“接受版本是否为 0”等弱信号推断：
     * 返回 {@code false} 的实现（测试替身/只归档帧的适配器）由调用方在本地采纳候选投影；
     * 返回 {@code true} 的实现必须严格执行“候选被脚本接受且版本一致才采纳”。
     */
    default boolean supportsUiSnapshotMaterialization() {
        return false;
    }

    /**
     * 本轮当前的<b>有效回放窗口</b>（条）：生产实现返回与本轮落档同一个值
     * （条数窗口经字节预算收窄后的等效窗口）。调用方据此把"自上次成功检查点以来累积的 delta 条目"
     * 限制在同一量级，避免只有边界帧才裁剪导致尾部无界。
     *
     * <p>{@code <= 0} = 无法提供（测试替身/只归档帧的适配器）⇒ 调用方<b>不启用</b> delta 检查点，
     * 行为与引入该能力前一致。
     */
    default int effectiveReplayWindow(String runId) {
        return 0;
    }

    /**
     * 边界帧的<b>候选快照</b>：{@code json} 内的 {@code coveredSeq} 与段序号以
     * {@code placeholderSeq} 占位，原子落档脚本把最终归档号替换后，与帧落档、版本推进同拍写入。
     *
     * <p>{@code delta} 帧不物化（不传候选），其内容只由 Stream 增量承担。
     *
     * @param placeholderSeq 候选快照里的号占位（写入前必须由实现替换为最终归档号）
     * @param json           候选快照 JSON（已含当前帧与对应 pending 更新）
     * @param version        候选快照版本（独立于 seq 的单调版本）
     */
    record SnapshotCandidate(long placeholderSeq, String json, long version) {
    }

    /**
     * 边界帧<b>原子物化</b>：帧归档、{@code ai:uisnap} 与 {@code ai:uiver} 在同一次脚本里推进。
     *
     * <p>默认实现（测试替身）忽略候选快照，仅归档帧；生产实现见 {@link RedisFrameStore}。
     */
    default AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
                                              SnapshotCandidate snapshot, long expectedEpoch) {
        return appendAndAllocateSeq(runId, frame, payloadFactory, expectedEpoch);
    }

    /**
     * 按序号回读：返回 {@code seq > afterSeq} 的帧（升序）。
     *
     * <p>生产实现按 Stream entry ID {@code <afterSeq+1>-0} 精确取差量。
     *
     * <p><b>空结果 ≠ 证明"没有帧"</b>：读失败（Redis 抖动、目标 5.0 拒绝非法 stream ID 等）
     * <b>不会以异常表达，但结果可能为空、也可能缺失失败侧的那部分帧</b>。因此调用方既不得把"空"
     * 也不得把"帧少了几条"当成"该 run 确实没有新帧"的证明。实现侧以 WARN 留痕：带
     * {@code runId}；读失败同时计入
     * {@link com.example.configmgr.ai.observe.RedisDegradation} 的 A3/A4 计数
     * （{@code /api/ai/health} 的 {@code redis.degradations}），"空流"不计数 —— 两者因此可区分。
     *
     * <p><b>不抛异常只承诺生产实现</b>：{@link RedisFrameStore} 吞掉读失败不抛（回放与唤醒
     * 补帧不能被一次读抖动打断）；不覆写本方法的其它实现不在本承诺内。
     *
     * @param afterSeq 前端已知的最大序号（0 = 全量）
     * @param limit    最多返回多少帧；{@code <= 0} = 不限（回放批用）
     */
    List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit);

    /**
     * 带降级标记的回读：{@code degraded=true} = 本次读有失败/有窗口被跳过，
     * 结果<b>不是</b>"该 run 确实没有新帧"的证明。
     *
     * <p>实现必须把 A3/A4 的失败信号真正传到调用方。
     */
    ReadResult readFromWithStatus(String runId, long afterSeq, int limit);

    /**
     * <b>回放元数据的廉价探测</b>：只回 {@code degraded/truncated/缺口区间}，<b>不读取也不解析</b>
     * 正文帧。分页回放的第一页因此可以用 {@link #readRawFrom} 做真实 COUNT 读取，而不必为了
     * {@code archive-trimmed} 头先整窗 {@code readFrom} 再裁剪。
     *
     * <p>生产实现 {@link RedisFrameStore} 为末号 + 裁剪低水位的单次探测。
     */
    ReadResult replayMeta(String runId, long afterSeq);

    /**
     * 事件日志里<b>已落档</b>的最大序号；读失败返回 {@link OptionalLong#empty()}，不得折成 0。
     */
    OptionalLong lastSeqIfKnown(String runId);

    /**
     * 归档原文的一条（{@code json} = 落档时写进 Stream 的那段 {@code frame} 字段）。
     *
     * <p>为什么要"原文"口：交付前的<b>补齐</b>与<b>唤醒补帧</b>一次可能投几十帧，
     * 若都走 {@code readFrom}（反序列化成 {@code Map} 再序列化）就多两遍 CPU。
     * <b>生产实现（{@link RedisFrameStore}）返回归档原文（逐字节一致）</b>。
     */
    record RawFrame(long seq, String json) {
    }

    /**
     * 按序号读取<b>归档原文</b>（{@code seq > afterSeq}，升序，最多 {@code limit} 条）。
     *
     * <p>无法返回原文的实现返回空列表，调用方必须回落到 {@link #readFrom} 并按"语义等价"处理
     * （不承诺与归档逐字节相同）。读失败同样返回空列表（调用方按"补不到"处理，不阻塞投递链）。
     */
    List<RawFrame> readRawFrom(String runId, long afterSeq, int limit);

    /**
     * 带真实 Stream entry ID 的归档原文。
     */
    record RawEntryFrame(String entryId, long seq, String json) {
    }

    /**
     * 物理分页结果；degraded=true 时不得把空页当成归档末尾。
     */
    record RawEntryPage(List<RawEntryFrame> frames, boolean degraded) {
    }

    /**
     * 从指定物理 entry ID 之后读取，预算只按实际条目数计算。null = 实现不支持该读口。
     */
    RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit);

    /**
     * 一次回读的结果：帧、是否降级（读失败）、是否<b>明确截断</b>。
     *
     * <p><b>{@code truncated}</b>（经 reattach 响应头
     * {@code archive-trimmed} / {@code archive-from} / {@code archive-to} 暴露给前端）：
     * 本次回放<b>确实跳过了不可回放的区间</b> —— 判据是<b>真实裁剪低水位</b>
     * （{@code ai:xtrim}，由原子落档脚本在观察到"幸存首条被推高"时记录），
     * 即 {@code afterSeq + 1 < 低水位}；<b>不</b>看"号是否连续"（生产上跳号是正常形态：
     * 降级重试、遗留墙钟 ID、失败重试），也<b>不</b>用"首条 &gt; afterSeq+1"猜。
     * 老流没有低水位 ⇒ 不下结论（{@code truncated=false}）。
     * 与 {@code degraded} 的分工：{@code degraded} = "这次读失败，可信度未知"（应重试）；
     * {@code truncated} = "读成功了，但归档窗口已经翻过去了"（提示不可完整恢复，不必重试）。
     *
     * <p>{@code trimmedFromSeq}/{@code trimmedToSeq} = 缺口区间的<b>含端点</b>边界
     * （全量回放：{@code min(游标+1, 窗口外首条)} 到 {@code max(低水位-1, 窗口头之前那条)}；
     * 差量读：{@code afterSeq+1} 到 {@code 低水位-1}；未截断时为 {@code 0/0}），
     * 对外即 reattach 响应头 {@code archive-from}/{@code archive-to}。
     *
     * <p><b>它们是缺口区间的保守边界，不是"逐号清单"</b>：生产允许跳号（降级重试、遗留墙钟 ID、
     * 失败后重试都会跳），因此区间内的号<b>不保证每个都真实存在过</b> —— 边界只能保证
     * "此区间之外的帧不受本次裁剪影响"，消费方据此提示"不可完整恢复 [from, to]"即可，
     * 不得把区间长度当成"丢了多少帧"，也不得逐个号去对账。
     */
    record ReadResult(List<Map<String, Object>> frames, boolean degraded, boolean truncated, long trimmedFromSeq,
                      long trimmedToSeq) {
    }

    /**
     * 事件日志里<b>已落档</b>的最大序号（无帧 = 0；读失败的生产实现返回 -1，见 {@link #lastSeqIfKnown}）。
     */
    long lastSeq(String runId);

    /**
     * <b>终态释放</b>本轮的进程内簿记（帧序号/资源修复批）。
     *
     * <p>只清"本进程为这一轮记的东西"（降级号、观察到的最大载荷、每轮一次的告警位），
     * <b>不动事件日志与序号键</b>：它们按 session TTL 自然到期，回收之后的重挂/续跑仍按归档回放。
     * 由终态出口（{@code RunRegistry#close}）调用 —— 谁结束谁释放，长跑实例上才不会被
     * "每轮一条、只增不减"的进程内 Map 拖住。
     */
    void forget(String runId);

}
