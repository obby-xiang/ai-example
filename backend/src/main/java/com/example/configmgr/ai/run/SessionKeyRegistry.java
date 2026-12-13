package com.example.configmgr.ai.run;

import com.example.configmgr.ai.feedback.RedisFeedbackStore;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import org.apache.commons.collections4.CollectionUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * 会话级键族的<b>唯一登记表</b>（超时面治理批① 第 11 项）。
 *
 * <h2>为什么要有这张表</h2>
 * "哪些 Redis 键活多久、由谁续期"涉及三处：{@link RunStore#renewSuspensionTtl}
 * （挂起数据自有 TTL 面，9 类）、{@link RunStore#touchActiveRun}（用户读/决策追加 5 类）、
 * {@link CancellationRegistry}（取消标志，TTL 自己算 `total-budget × 2`）。分散维护时，
 * 新增一个"与会话同寿"的键必然漏一处（取消标志就是漏掉的那一处：会话 24h、取消信号只有 10min）。
 * 本表把"键族 → 作用域 → 续期面 → 说明"一次登记，续期动作只从本表派生。
 *
 * <h2>三档续期面（口径固定；改档 = 改语义，须同步用例）</h2>
 * <ul>
 * <li>{@link Renewal#HEARTBEAT}：挂起数据自有 TTL 面，仅供明确用户读侧的续期路径使用；
 * ConfirmGate 后台心跳不调用。<b>键数 = 9</b>（快照 / 轻量状态 / 待决 / seq / 事件 Stream / xtrim /
 * UI 快照 / UI 快照版本 / 终态 outbox）；
 * {@code RunStoreSlidingTtlTest} 断言<b>每个应续的键都续到了</b>（L-139 后不再锁调用次数形态，
 * 因为逐键 try 下"某键失败"不应改变其余键的续期）。</li>
 * <li>{@link Renewal#READ}：任何实例的读/决策（{@code touchActiveRun}）在心跳面<b>之上追加</b>的键
 * （与心跳面不重叠，避免同一键一拍发两次 EXPIRE）：契约位 {@code ai:req} / 决策 guard {@code ai:decided} /
 * fence {@code ai:fence:run} + <b>{@code ai:cancel}</b>（取消信号随会话共亡
 * —— 它不该比会话先死）+ <b>取号计数器 {@code ai:lease:epoch:{c:<cid>}:<runId>}</b>（per-run，
 * 必须与 fence 同面：号比 fence 先过期 = 新租约从 1 起算、被残留 fence 拒死）。</li>
 * <li>{@link Renewal#WRITE}：随写续期（写路径各自 SET/EXPIRE 整额 TTL）。只登记，不参与上面两个面。</li>
 * </ul>
 *
 * <h2>显式不进本表（分类而不遗漏）</h2>
 * <ul>
 * <li><b>全局键</b>：无 tag 资源锁的 {@code ai:lease:epoch}（<b>不参与 fencing</b>，只作资源锁 token
 * 编号）；run/claim 的计数器在 {@code ai:lease:epoch:} 下按 tag + 完整后缀派生，已登记在本表读侧；</li>
 * <li><b>短命协调键</b>：{@code ai:lock:task|job:* } 与 {@code ai:lease:run:*}（短临界区/租约，不随会话续期）。</li>
 * </ul>
 *
 * <h2>两套数字要说清（当前为 20 / 16）</h2>
 * <ul>
 * <li><b>本表的 run 级登记 = 20 条</b>（见 {@link #RUN_KEY_COUNT}）：快照 / 轻量状态 / 待决 / seq /
 * 事件 Stream / xtrim / UI 快照 / UI 快照版本 / 终态 outbox（心跳 9）＋ req / decided / fence / cancel（读侧 4）＋
 * beat / ledger / idem / activity / claim / observed（随写 6）＋ <b>per-run 取号计数器</b>（读侧，与 fence 同面）。
 * 本表只登记"谁需要被续期"，不登记"谁要被删除"。</li>
 * <li><b>{@code deleteRun} 手里的 = 16 个</b>：本表 20 条里去掉 {@code ai:beat:} / {@code ai:activity:}
 * / {@code ai:cancel:} / {@code ai:observed:}（各自按 TTL 走），加上本表不登记的 {@code ai:lease:run:}；
 * {@code ai:xtrim:} 由销毁流程的观测键精确删除（不在 16 键内）。
 * 两套数字不同不是笔误 —— 一个是"续期面"，一个是"同生同死面"。</li>
 * </ul>
 *
 * <h2>hash tag 口径（B23L1 批① Cluster 硬阻断）</h2>
 * 判定标准 = <b>"它是不是 {@code deleteRun} 手里那一轮 16 键中的一员"</b>（这一族全部同 tag ⇒ 同槽）：
 * <ul>
 * <li><b>带 {@code {c:<escaped-conversationId>}} 会话槽 tag</b>（16 键，全在 {@link RunStore} 的键方法里；
 * runId 非法 = 拼键失败，不存在无归属键形）：
 * {@code ai:run:} / {@code ai:runstate:} / {@code ai:pending:} / {@code ai:claim:} /
 * {@code ai:ledger:} / {@code ai:idem:} /
 * {@code ai:seq:} / {@code ai:xevents:} / {@code ai:lease:run:} /
 * {@code ai:fence:run:} / {@code ai:req:} / {@code ai:decided:} / {@code ai:lease:epoch:}（取号）/
 * {@code ai:uisnap:} / {@code ai:uiver:}。
 * 三条多键脚本靠它同槽：{@code FENCED_SET}（快照+fence）、{@code IDEM_PUSH}（台账+索引）、
 * {@code ACQUIRE}（租约+计数器 —— 号与占用必须同序）；{@code deleteRun} 的 16 键
 * {@code DEL} 也靠它回到"一条命令、原子生效"。
 * 取键一律走 {@link RunStore#runScopedKey(String, String)}（{@code RedisFrameStore} 的两族键同理）；</li>
 * <li><b>裸前缀 + 身份段</b>（{@code ai:beat:} / {@code ai:activity:} /
 * {@code ai:observed:}）：只进单键命令、不在 16 键里，无需同槽 —— 给它们加 tag 只牺牲分布，
 * 没有收益（{@code ai:activity} 的写是单键 Lua 原子 max，见 {@code RunStore#touchBusinessActivity}）。
 * 身份隔离靠 <b>{@code <tenantId>:<userId>:} 段</b>（{@code TenantKeyScope}），不靠 tag；
 * 本表登记同样用 {@code TenantKeyScope.scoped(prefix, runId)} 装配，与
 * {@code RunStore#beatKey}/{@code activityKey} 逐字同键（无上下文 = 拼键失败）。
 * {@code ai:cancel:} 例外：与工具认领共用 run tag，供认领 Lua 同槽检查。</li>
 * </ul>
 * <p><b>禁止项</b>：单键脚本（RENEW/VERIFY/RELEASE/COMPARE_DELETE）与
 * {@code kb:cache:*} / {@code ai:session:*} <b>一律不加 tag</b>
 * —— 加了只牺牲分布，且会把热点压进单槽。
 *
 * <p>
 * 本表是<b>声明</b>，不是"续期执行器"：执行点仍在 {@link RunStore}（它持有 Redis 与 TTL 配置），
 * 但取键一律走 {@link #renewalKeys(Renewal)} —— 新增键只改这张表。
 */
public final class SessionKeyRegistry {

    /**
     * 续期面。
     */
    public enum Renewal {

        /**
         * 挂起数据自有 TTL 面（9 类）；只由明确用户读侧的续期路径使用。
         */
        HEARTBEAT,

        /**
         * 读/决策触发的续期（<b>心跳面之上追加</b>：契约位 2 + fence + 取号计数器 + 取消信号 = 5；
         * 与心跳面不重叠）。取号计数器必须跟 fence 同面：号一旦比 fence 先过期，新租约就会从 1 起算
         * 并被残留 fence 拒死。
         */
        READ,

        /**
         * 随写续期（只登记，不进上面两面）。
         */
        WRITE

    }

    /**
     * 作用域：run 级（键名带 runId）或 session 级（键名带 sessionId）。
     */
    public enum Scope {

        RUN,

        SESSION

    }

    /**
     * 一条登记。
     *
     * @param prefix   键前缀（文档/grep 的锚点）
     * @param sample   样例键名（`<runId>` / `<sessionId>` 占位）
     * @param scope    作用域
     * @param renewals 参与哪些续期面（只含 WRITE = 只在写路径续期）
     * @param note     一句话语义
     */
    public record Entry(String prefix, String sample, Scope scope, List<Renewal> renewals, String note) {

        boolean renews(Renewal renewal) {
            return this.renewals.contains(renewal);
        }

    }

    /**
     * run 级键的键名装配器（与 {@link RunStore} / {@link CancellationRegistry} 的公开键方法一一对应）。
     */
    private record RunKey(String prefix, Function<String, String> builder, List<Renewal> renewals, String note) {

    }

    private static final String SAMPLE_RUN_ID = "sample-conversation.00000000-0000-0000-0000-000000000000";

    private static final List<RunKey> RUN_KEYS = runKeys();

    private static final List<Entry> ENTRIES = buildEntries();

    /**
     * run 级登记条数（20：9 心跳 + 5 读侧追加〔含取号计数器〕+ 6 随写）。
     */
    public static final int RUN_KEY_COUNT = CollectionUtils.size(RUN_KEYS);

    private SessionKeyRegistry() {
    }

    private static List<RunKey> runKeys() {
        List<RunKey> keys = new ArrayList<>();
        addHeartbeatKeys(keys);
        addReadKeys(keys);
        addWriteKeys(keys);
        return List.copyOf(keys);
    }

    private static void addHeartbeatKeys(List<RunKey> keys) {
        // 1) 挂起期心跳面（9 类）：会话活着，卡的后台数据就活着
        keys.add(new RunKey(RunStore.RUN_PREFIX, runId -> RunStore.runScopedKey(RunStore.RUN_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "轮快照（含挂起中的 assistant(tool_calls)）"));
        keys.add(new RunKey(RunStore.RUN_STATE_PREFIX,
                runId -> RunStore.runScopedKey(RunStore.RUN_STATE_PREFIX, runId), List.of(Renewal.HEARTBEAT),
                "轻量状态键（判活/取消优先守卫；与快照同槽同寿）"));
        keys.add(new RunKey(RunStore.PENDING_PREFIX, runId -> RunStore.runScopedKey(RunStore.PENDING_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "待决条目（人的决策落点）"));
        keys.add(new RunKey(RunStore.SEQ_PREFIX, runId -> RunStore.runScopedKey(RunStore.SEQ_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "已发放序号（差量补发锚点，与 RedisFrameStore#seqKey 同键）"));
        keys.add(new RunKey(RunStore.XEVENTS_PREFIX, runId -> RunStore.runScopedKey(RunStore.XEVENTS_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "事件日志 Stream（回放真值，与 RedisFrameStore#streamKey 同键）"));
        keys.add(new RunKey(RedisFrameStore.XTRIM_PREFIX,
                runId -> RunStore.runScopedKey(RedisFrameStore.XTRIM_PREFIX, runId), List.of(Renewal.HEARTBEAT),
                "归档裁剪低水位（只升不降；随真实活动续期，只续现存键）"));
        keys.add(new RunKey(RunStore.UI_SNAPSHOT_PREFIX,
                runId -> RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, runId), List.of(Renewal.HEARTBEAT),
                "UI 恢复快照（整体替换；与 ai:run 同槽同寿）"));
        keys.add(new RunKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX,
                runId -> RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "UI 快照版本（CAS/fence 对账；与快照同槽同寿）"));
        keys.add(new RunKey(RunStore.TERMINAL_OUTBOX_PREFIX,
                runId -> RunStore.runScopedKey(RunStore.TERMINAL_OUTBOX_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "终态待转发 outbox（relay 未完成前与 run 同寿）"));
    }

    private static void addReadKeys(List<RunKey> keys) {
        // 2) 读侧续期面追加（契约位 / 决策 guard / fence / 取消信号）
        keys.add(new RunKey(RunStore.REQ_PREFIX, runId -> RunStore.runScopedKey(RunStore.REQ_PREFIX, runId),
                List.of(Renewal.READ), "请求帧已发位（L0 契约位）"));
        keys.add(new RunKey(RunStore.DECIDED_PREFIX, runId -> RunStore.runScopedKey(RunStore.DECIDED_PREFIX, runId),
                List.of(Renewal.READ), "决策 guard / WAL"));
        keys.add(new RunKey(RunStore.FENCE_RUN_PREFIX,
                runId -> RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, runId), List.of(Renewal.READ),
                "fence 号（与快照同寿、同槽，防号被推回）"));
        keys.add(new RunKey(LeaseService.EPOCH_PREFIX,
                runId -> RunStore.runScopedKey(LeaseService.EPOCH_PREFIX, runId), List.of(Renewal.READ),
                "取号计数器（per-run、与租约键同槽；与 fence 同面同寿）"));
        keys.add(new RunKey(CancellationRegistry.CANCEL_PREFIX, CancellationRegistry::cancelKey, List.of(Renewal.READ),
                "取消标志（带身份段；随会话共亡）"));
    }

    private static void addWriteKeys(List<RunKey> keys) {
        // 3) 随写续期（只登记）
        keys.add(new RunKey(RunStore.BEAT_PREFIX,
                runId -> TenantKeyScope.scoped(RunStore.BEAT_PREFIX, runId), List.of(Renewal.WRITE),
                "心跳活动戳（裸前缀 + 身份段，与 RunStore#beatKey 同键）"));
        keys.add(new RunKey(RunStore.ACTIVITY_PREFIX,
                runId -> TenantKeyScope.scoped(RunStore.ACTIVITY_PREFIX, runId), List.of(Renewal.WRITE),
                "业务活动锚点（非心跳；裸前缀 + 身份段，与 RunStore#activityKey 同键）"));
        keys.add(new RunKey(RunStore.LEDGER_PREFIX, runId -> RunStore.runScopedKey(RunStore.LEDGER_PREFIX, runId),
                List.of(Renewal.WRITE), "工具执行台账（与幂等索引同槽；只追加、永不 LTRIM）"));
        keys.add(new RunKey(RunStore.IDEM_PREFIX, runId -> RunStore.runScopedKey(RunStore.IDEM_PREFIX, runId),
                List.of(Renewal.WRITE), "幂等索引（与台账同槽；同一 HASH 内承载计数用元数据投影 ~meta:）"));
        keys.add(new RunKey(RunStore.CLAIM_PREFIX, runId -> RunStore.runScopedKey(RunStore.CLAIM_PREFIX, runId),
                List.of(Renewal.WRITE), "工具执行认领位（持久执行证据；随会话续期，不是短租约）"));
        keys.add(new RunKey(SettlementObservationStore.KEY_PREFIX,
                runId -> TenantKeyScope.scoped(SettlementObservationStore.KEY_PREFIX, runId), List.of(Renewal.WRITE),
                "工具结算观测位（裸前缀 + 身份段；随会话续期）"));
    }

    private static List<Entry> buildEntries() {
        List<Entry> all = new ArrayList<>();
        for (RunKey key : RUN_KEYS) {
            all.add(new Entry(key.prefix(), sampleKey(key.prefix()), Scope.RUN, key.renewals(), key.note()));
        }
        // session 级：键名带 sessionId（不是 runId），续期随各自写/读路径
        all.add(new Entry(RunStore.SESSION_CURRENT_PREFIX, RunStore.SESSION_CURRENT_PREFIX + "<sessionId>",
                Scope.SESSION, List.of(Renewal.WRITE), "session → 当前挂起轮索引"));
        all.add(new Entry(RunStore.CONTEXT_PREFIX, RunStore.CONTEXT_PREFIX + "<sessionId>", Scope.SESSION,
                List.of(Renewal.WRITE), "上下文真值 HASH"));
        all.add(new Entry(RunStore.CONTEXT_LEDGER_PREFIX, RunStore.CONTEXT_LEDGER_PREFIX + "<sessionId>",
                Scope.SESSION, List.of(Renewal.WRITE), "压缩事件台账 LIST"));
        all.add(new Entry(RunStore.SAFETY_PREFIX, RunStore.SAFETY_PREFIX + "<sessionId>", Scope.SESSION,
                List.of(Renewal.WRITE), "安全事件台账 LIST"));
        all.add(new Entry(RedisFeedbackStore.KEY_PREFIX,
                RedisFeedbackStore.KEY_PREFIX + "<tenantId>:<userId>:<sessionId>", Scope.SESSION,
                List.of(Renewal.WRITE), "对话内赞踩反馈 HASH（field=messageId；写时内容 TTL，会话销毁精确删除）"));
        all.add(new Entry(CreateTaskDraftStore.KEY_PREFIX,
                CreateTaskDraftStore.KEY_PREFIX + "{<tenantId>:<userId>:session:<sessionId>}", Scope.SESSION,
                List.of(Renewal.WRITE), "create_task 候选草案 HASH（字段 = taskId；会话销毁按同一键删除）"));
        all.add(new Entry(SessionActivityRenewal.SHARD_CURSOR_PREFIX,
                SessionActivityRenewal.SHARD_CURSOR_PREFIX + "<sessionId>", Scope.SESSION, List.of(Renewal.WRITE),
                "会话活动续期游标 HASH（run/暂存各一页游标及按 run 的表单游标字段；SessionActivityRenewal 单键脚本推进并续期，会话销毁删除）"));
        return Collections.unmodifiableList(all);
    }

    /**
     * 登记样例键（<b>静态生成，不读线程身份</b>）：类加载发生在任意线程上，不能调用按当前上下文
     * 拼键的真实入口；run 级键改用固定的合法样例 runId（会话槽由 runId 自带），
     * 取号计数器按同一合法 runId 展示为 {@code ai:lease:epoch:{c:<cid>}:<runId>}；
     * 单键身份键用固定身份占位，只服务文档/断言里的键形展示。
     */
    private static String sampleKey(String prefix) {
        if (Objects.equals(RunStore.BEAT_PREFIX, prefix) || Objects.equals(RunStore.ACTIVITY_PREFIX, prefix)
                || Objects.equals(SettlementObservationStore.KEY_PREFIX, prefix)) {
            return TenantKeyScope.scoped(prefix, 1L, 1L, "<runId>");
        }
        return RunKeyScope.scoped(prefix, SAMPLE_RUN_ID);
    }

    /**
     * 全部登记（run 级 20 条 + session 级 7 条）。
     */
    public static List<Entry> entries() {
        return ENTRIES;
    }

    /**
     * 某一续期面的 run 级键装配器（顺序稳定 = 心跳 9 类先、读侧追加在后）。
     *
     * <p>只返回 run 级：session 级键（`*:<sessionId>`）在续期点由调用方单独处理
     * （{@code RunStore#renewSessionCurrent}），因为它的入参是 sessionId 而不是 runId。
     */
    public static List<Function<String, String>> renewalKeys(Renewal renewal) {
        List<Function<String, String>> keys = new ArrayList<>();
        for (RunKey key : RUN_KEYS) {
            if (key.renewals().contains(renewal)) {
                keys.add(key.builder());
            }
        }
        return List.copyOf(keys);
    }

    /**
     * 某续期面的键前缀清单（断言用：心跳面必须恰好 9 条）。
     */
    public static List<String> renewalPrefixes(Renewal renewal) {
        List<String> prefixes = new ArrayList<>();
        for (Entry entry : ENTRIES) {
            if (entry.scope() == Scope.RUN && entry.renews(renewal)) {
                prefixes.add(entry.prefix());
            }
        }
        return List.copyOf(prefixes);
    }

}
