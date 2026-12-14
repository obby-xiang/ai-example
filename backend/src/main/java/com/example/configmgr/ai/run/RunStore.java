package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.feedback.RedisFeedbackStore;
import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.common.jackson.JsonValues;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.ByteRecord;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 挂起态与台账的 Redis 外置存储（S4.2 §2 {@code run/RunStore}，移植自 SP-02 同名实现）。
 *
 * <h2>键结构（run 级键<b>全部带滑动 TTL</b> = 会话内容 TTL〔口子 + 固定 2h，默认 26h〕，前缀 {@code ai:}）</h2>
 * <p>
 * <b>无绝对上限</b>：每次写键/心跳都把该键重新养满一个 TTL，
 * 挂起等待期间的心跳按<b>约 60s 的资源档</b>续期（2s 那一拍只管心跳帧/取消发现/租约）——
 * 会话活着，卡的后台数据就活着。
 * <p><b>hash tag（B3c·R31 会话槽）</b>：run 级键的"一轮 16 键"<b>全部</b>带
 * {@code {c:<escaped-conversationId>}} tag（如 {@code ai:run:{c:<cid>}:<runId>}），
 * 见 {@link #runTag(String)} —— runId 非法时拼键直接失败，不存在无归属 run 键；
 * 既是多键脚本的同槽前提，也让 {@link #deleteRun} 的 16 键 {@code DEL} 回到"一条命令、原子生效"。
 * {@code ai:cancel:} 与认领共用同一 tag，供取消检查与 claim 原子推进；{@code ai:beat:} 只进单键命令、
 * 不加 tag。下文的键形为可读性省去 tag。</p>
 * <ul>
 * <li>{@code ai:run:<runId>} STRING（JSON）—— {@link RunSnapshot}：完整请求历史 +
 * 挂起中的 {@code assistant(tool_calls)} + 状态 + 上下文；</li>
 * <li>{@code ai:runstate:<runId>} STRING —— <b>轻量状态键</b>（值 = 状态串，如 {@code RUNNING}）：
 * 与快照<b>同 hash tag、同 TTL</b>，在每一条状态写 Lua 里与快照一起落库（创建 / 条件创建 /
 * fence 写 / 取消优先守卫），{@code deleteRun} 一并删除、心跳与读侧续期面一并续期。
 * <b>存在的意义</b>：判活（{@code activeRunIds} / {@code isSnapshotNotTerminal}）只需要一个状态串，
 * 不必把整份快照（含整窗 {@code messageJson}）反序列化成对象图。取消优先守卫也先读它，
 * <b>缺失时回退 cjson 解析现存快照</b>（写失败/被淘汰），因此不是正确性依赖面；</li>
 * <li>{@code ai:recovery:due} ZSET —— 全局恢复候选，成员为 {@code tenantId/userId/runId}，
 * score 为下一次恢复检查时刻；按身份另有同形窄 due 索引供手工扫描使用。列表使用按身份
 * {@code ai:runs:<tenant>:<user>} ZSET，读取走有界分页，不再整键 {@code ZRANGE 0 -1}。
 * 快照写后物化这些索引，终态只移出恢复面；创建路径不清理索引，恢复扫描与列表分页各自以
 * 最多 64 个成员做低频有界对账（快照与轻量状态键都不存在的死成员才摘除，键级 TTL 只是兜底）。
 * 全局与身份索引只分别执行单键命令，不做跨槽多键操作；</li>
 * <li>{@code ai:pending:<runId>} HASH（field=toolCallId）—— {@link PendingToolCall}
 * （确认门/前端工具的输入落点，重启后仍可读）；</li>
 * <li>{@code ai:claim:<runId>} HASH（field=toolCallId，value=<b>{@code <epoch>|<instanceId>}</b>）——
 * <b>执行认领</b>：SP-02 §6 遗留的"executed 标记在执行返回后才写 ⇒ 最坏情况重复执行"窗口，
 * 本实现把 fence、状态、标记和完整条目收敛到一条同槽 Lua，执行动作只能由认领成功的实例发起；
 * B23L1 批②a 起值前置了租约 epoch（认领能与续跑权对账），读口 {@link #claimedBy} 剥前缀，
 * 对外返回值形态不变；</li>
 * <li>{@code ai:req:<runId>} HASH（field=toolCallId，value=置位时刻毫秒）—— <b>请求帧已发</b>位
 * （L0 的 {@code req}）：{@code HSETNX} 首写者胜，<b>不再回写条目本身</b>（回写会把并发落库的
 * 决策覆盖回 PENDING，见 M-2）；读侧 {@link #pending}/{@link #pendings} 读出后合并该位；</li>
 * <li>{@code ai:decided:<runId>} HASH（field=toolCallId，value={@code <status>|<atMs>|<instanceId>}）——
 * <b>决策 guard / WAL</b>：新决策与完整 pending 由 {@code DECIDE_PENDING} 同槽原子写入；
 * 另一实例已落 guard、本实例条目仍为 PENDING 的半状态由同值条件修补收敛（WAL 补齐）；</li>
 * <li>{@code ai:lease:run:<runId>} STRING（value={@code <epoch>|<instanceId>}，TTL 30s；带会话槽 run tag）——
 * <b>续跑权租约</b>（B23L1 批②a；{@link LeaseService}）：持租者才是本轮的续跑主人，
 * 续租失败即被别的实例接管；</li>
 * <li>{@code ai:fence:run:<runId>} STRING —— <b>fence</b>：已落库的最大 epoch。
 * {@link #save} 在持租时走 Lua fence 写（{@code fence ≤ epoch} 才写，并把 fence 推到该 epoch）；
 * TTL 随快照。无租约（降级/单实例）时保持 plain {@code SET}（不拒写）；</li>
 * <li>{@code ai:ledger:<runId>} LIST（JSON）—— 工具执行台账：每次<b>真实执行完成</b>一条，
 * 含 {@code executedBy} 实例标识，是跨进程"不重放"的判据。<b>只追加、永不 {@code LTRIM}</b>：
 * 台账下标是 {@code ai:idem} 索引的指针，裁掉旧条目会让索引指向错记录；</li>
 * <li>{@code ai:idem:<runId>} HASH（B23L1 批③a）—— 工具执行的<b>幂等索引</b>：
 * field={@code <runId>:<toolCallId>}，value={@code <listIndex>|<outcome>|<code>|<executedBy>|<atMs>}，
 * 与台账记录在<b>同一条 Lua</b> 里写入（{@code RPUSH} + {@code HSETNX}）；读口 {@link #idemFor}
 * 命中即 {@code LINDEX} 取回原记录（O(N)，N 为到达该索引需遍历的元素数，即索引位置），
 * 未命中回落 {@link #ledgerFor} 扫描（索引不完整对账）。
 * 同一个 HASH 里还以保留字段 {@code ~meta:<listIndex>} 存<b>元数据投影</b>
 * （{@code name/atMs/toolCallId}，不含 {@code resultText}），供 {@link #ledgerCounts}/{@link #ledgerCountSince}
 * 免读正文；它与索引同槽、同 TTL、同一次 {@code DEL}，不改变索引 field/value 任何一位；</li>
 * <li>{@code ai:lock:task:<taskId>} / {@code ai:lock:job:<taskId>:<JOBTYPE>} STRING
 * （B23L1 批③a；{@code com.example.configmgr.ai.run.LeaseKeys}）—— <b>L1 资源互斥</b>：
 * 按 taskId 记（不是 runId），值 = {@code <epoch>|<owner>}，TTL = {@code app.ai.lease.resource-ttl}；
 * 轮次回收（{@link #deleteRun}）<b>不</b>清这两键（见该方法注）；</li>
 * <li>{@code ai:xevents:<runId>} Stream —— <b>事件日志真值</b>（B23L1 批①）：{@code XADD ... MAXLEN ~ 6000}，
 * 字段 {@code seq} + 帧 JSON（崩溃前的帧不随进程消失，供 {@code GET /api/ai/events/{runId}} 重挂时回放）；
 * 每帧带单调 {@code seq}（T6 的差量补发判据），<b>心跳帧不入本归档</b>（T7，改记 {@code ai:beat:<runId>}）。
 * 单/多实例同一实现，回放 = 按 {@code seq} 读 Stream（见 {@link FrameStore}）；</li>
 * <li>{@code ai:beat:<runId>} STRING —— 心跳活动戳（毫秒时刻，TTL 随心跳续期）：
 * 心跳不占归档窗口，但"这一轮最近有过活动"仍可跨进程判定（<b>只证明进程还活着</b>，
 * 不是业务前进的证据 —— 僵尸判据看 {@code ai:activity}）；</li>
 * <li>{@code ai:activity:<runId>} STRING —— <b>业务活动锚点</b>（R1-09）：最近一条非心跳业务帧的
 * {@code atMs}，出帧点刷新；与事件日志 Stream 尾部取 max 后作为
 * {@link #lastActivityAtMs(String)} 的返回值（僵尸判据的输入，心跳不参与）；</li>
 * <li>{@code ai:seq:<runId>} STRING —— <b>已发放的最大业务 seq</b>（T3-2）：每个业务帧发放
 * 序号时 {@code SET} 一次并随帧刷新 TTL=session-ttl（与归档同寿）。delta 帧跳过归档后
 * "归档末帧"不再是可靠的续号锚点，跨进程续号改由本键接管（候选 = max(归档末帧, ai:seq) + 1）。
 * <b>B23L1 批① 起本键是取号口</b>（{@code INCR}，跨实例原子），不再是"发放后登记"；</li>
 * <li>{@code ai:uisnap:<runId>} STRING（JSON）—— <b>UI 恢复快照</b>（{@code UiRunSnapshot}）：
 * 整体替换、与 {@code ai:run} 同 tag/同槽/同 TTL，{@code deleteRun} 一并删除；
 * 原子物化由后续批次在同一 run 槽脚本内完成；</li>
 * <li>{@code ai:uiver:<runId>} STRING —— <b>UI 快照版本</b>：CAS/fence 对账用，与快照同槽同寿；</li>
 * <li>{@code ai:session:current:<sessionId>} STRING（value=runId，T2b-D#1）——
 * session → 当前挂起轮的索引：挂起写入、轮终态清除、TTL 对齐 session-ttl（与会话/快照同寿）；
 * 仅供 {@code GET /api/ai/runs/current} 重建挂起态，<b>不承诺同 session 多页签共享</b>。</li>
 * </ul>
 *
 * <h2>硬规范①（外置先于阻塞）</h2>
 * 调用方必须在进入挂起等待<b>之前</b>调用 {@link #saveSuspended} 把
 * {@code assistant(tool_calls)} 与待决条目落进 Redis；进程内的等待对象（
 * {@code gate/ConfirmGate} 的闸门）只承担"唤醒"职责，不承载状态。
 */
@Slf4j
@Component
public class RunStore {

    public static final String RUN_PREFIX = "ai:run:";

    /**
     * 全局恢复候选：member=tenant/user/runId，score=下一次允许恢复检查的时刻。
     */
    public static final String RECOVERY_DUE_INDEX = "ai:recovery:due";

    public static final String RECOVERY_DUE_IDENTITY_PREFIX = "ai:recovery:due:";

    /**
     * 请求面列表的按身份窄索引（ZSET，score = 快照 {@code updatedAtMs}）；只进单键 ZSET 命令，
     * 不与全局索引做多键操作。读取走 {@link #runListPage(long, long, long, int)} 的有界分页。
     *
     * <p><b>成员生命周期</b>：写快照即登记（含终态，列表是历史发现面）；{@code deleteRun} 摘除；
     * 列表分页读到"快照与轻量状态键都不存在"的死成员时按 score CAS 摘除，恢复扫描的死成员对账
     * 也会顺手摘除。整键 TTL 跟随每次真实写入续期，只作兜底 —— 键级 TTL 无法表达成员级生命周期，
     * 成员级清理由上述有界对账负责。
     */
    public static final String RUN_LIST_INDEX_PREFIX = "ai:runs:";

    private static final int RECOVERY_RECONCILE_BATCH = 64;

    /**
     * 全局恢复索引的 run 级容量上限：满时只拒绝新增 member，既有 member 更新与 score-CAS 清理仍允许。
     */
    public static final int RECOVERY_DUE_CAPACITY = 10000;

    /**
     * 后台扫描单批最多读取的恢复候选数。
     */
    public static final int RECOVERY_DUE_BATCH_MAX = 100;

    /**
     * 持久化快照的严格读取器：字段拼错（出现未知键）必须解析失败，不得静默忽略。
     */
    private static final ObjectReader SNAPSHOT_READER = AiJsonUtils.OBJECT_MAPPER
            .readerFor(RunSnapshot.class)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /**
     * 列表单页默认条数（也是缺省上限的基准）：列表读取与逐条投影必须同时有界。
     */
    public static final int RUN_LIST_PAGE_SIZE = 64;

    /**
     * 列表单页硬上限（调用方传入更大值也按此截断）。
     */
    public static final int RUN_LIST_PAGE_MAX = 256;

    /**
     * 列表翻页实际生效的页大小（非正取默认值，超过硬上限截断）。
     *
     * <p>翻页响应回显的 {@code limit} 与 {@link #runListPage} 实际读取区间必须同源；
     * 控制器在服务不可用时构造空页也调用本方法，不得另写一份 clamp。
     */
    public static int effectiveRunListPageSize(int limit) {
        return limit <= 0 ? RUN_LIST_PAGE_SIZE : Math.min(limit, RUN_LIST_PAGE_MAX);
    }

    /**
     * 真实 run 写入登记 member，并在同一单键脚本内设置有界 TTL。
     */
    private static final RedisScript<Long> ZSET_INDEX_REGISTER_SCRIPT = new DefaultRedisScript<>("""
            redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    /**
     * 只有对应 member 仍存在才续期；读取活动不得重建索引或复活 member。
     */
    private static final RedisScript<Long> ZSET_MEMBER_PEXPIRE_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('ZSCORE', KEYS[1], ARGV[1]) then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """, Long.class);

    /**
     * 恢复索引登记：ZSCORE 先行；只有新增 member 才检查容量上限；TTL 只增不缩。
     * ARGV: member, dueAt, ttlMs, capacity。返回 1 成功、-1 容量满。
     */
    private static final RedisScript<Long> RECOVERY_MARK_DUE_SCRIPT = new DefaultRedisScript<>("""
            -- RECOVERY_MARK_DUE
            local existing = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if not existing then
              local count = redis.call('ZCARD', KEYS[1])
              if count >= tonumber(ARGV[4]) then return -1 end
            end
            redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
            local currentTtl = redis.call('PTTL', KEYS[1])
            local targetTtl = tonumber(ARGV[3])
            if currentTtl < targetTtl then redis.call('PEXPIRE', KEYS[1], targetTtl) end
            return 1
            """, Long.class);

    /**
     * 后台 defer：仅当 member 当前 score 等于读取值、新 score 严格更晚且 member 仍存在（ZADD XX）；
     * 不修改键 TTL，后台扫描不得延长业务生命周期。
     */
    private static final RedisScript<Long> RECOVERY_DEFER_SCRIPT = new DefaultRedisScript<>("""
            -- RECOVERY_DEFER
            local current = redis.call('ZSCORE', KEYS[1], ARGV[3])
            if not current or tonumber(current) ~= tonumber(ARGV[1]) then return 0 end
            if tonumber(ARGV[2]) <= tonumber(current) then return 0 end
            redis.call('ZADD', KEYS[1], 'XX', ARGV[2], ARGV[3])
            return 1
            """, Long.class);

    private static final RedisScript<Long> RECOVERY_REMOVE_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('ZSCORE', KEYS[1], ARGV[2])
            if not current or tonumber(current) ~= tonumber(ARGV[1]) then return 0 end
            redis.call('ZREM', KEYS[1], ARGV[2])
            return 1
            """, Long.class);

    private static final long RECOVERY_DEFER_TRANSIENT_MS = 30_000L;

    private static final long RECOVERY_DEFER_UNKNOWN_MS = 60_000L;

    private final AtomicLong recoveryReconcileOffset = new AtomicLong();

    /**
     * 轻量 run 状态键前缀（{@code ai:runstate:{c:<escaped-conversationId>}:<runId>}）。
     *
     * <p>与快照/待决/台账等 run 级键<b>同 hash tag</b>：因此能进同一条状态写 Lua（同槽，不
     * {@code CROSSSLOT}），也能随 {@link #deleteRun} 的原子 {@code DEL} 族一起消失。
     * 值与快照 {@code status} 同步维护（{@code CANCELLED} 亦覆盖 {@code cancelled=true} 形态）；
     * <b>缺失是合法状态</b>（状态键写失败、或键被淘汰）—— 读侧/守卫回退解析快照。
     */
    public static final String RUN_STATE_PREFIX = "ai:runstate:";

    public static final String PENDING_PREFIX = "ai:pending:";

    /**
     * 前端结局 continuation 认领的 stale 窗口（60s）：超过该时长未完成，其他实例才可接管。
     */
    public static final long CONTINUATION_STALE_MS = 60_000L;

    /**
     * 上下文真值 HASH 前缀（上下文统计与压缩专项批①；{@code ai:ctx:<sessionId>}）。
     */
    public static final String CONTEXT_PREFIX = "ai:ctx:";

    /**
     * 上下文台账 LIST 前缀（{@code ai:ctx:ledger:<sessionId>}，压缩事件，最近 20 条）。
     */
    public static final String CONTEXT_LEDGER_PREFIX = "ai:ctx:ledger:";

    /**
     * 已提交压缩事实（B3）：{@code ai:ctx:events:<tenantId>:<userId>:<sessionId>} LIST，新→旧。
     */
    public static final String CONTEXT_EVENTS_PREFIX = "ai:ctx:events:";

    /**
     * 安全事件台账前缀（防护批③ B3-7；{@code ai:safety:<sessionId>}）。
     *
     * <p>
     * 与 {@code ai:ctx:ledger:} 同一形态（LIST、新→旧、TTL 同会话），但<b>键族与写入方法相互独立</b>。
     * 条目只记 {@code atMs / runId / turnNo / ruleId / offset / length / action}，<b>无原文</b>。
     */
    public static final String SAFETY_PREFIX = "ai:safety:";

    /**
     * 安全事件台账保留条数（一个新版页面最多几十次命中，20 条够复盘一轮）。
     */
    public static final int SAFETY_LEDGER_MAX = 20;

    public static final String CLAIM_PREFIX = "ai:claim:";

    /**
     * 请求帧已发位（L0 的 {@code req}）的 HASH 键前缀（HSETNX 首写者胜）。
     */
    public static final String REQ_PREFIX = "ai:req:";

    /**
     * 决策 guard / WAL 的 HASH 键前缀。
     */
    public static final String DECIDED_PREFIX = "ai:decided:";

    /**
     * 续跑权租约键前缀（值 = {@code <epoch>|<instanceId>}）。
     */
    public static final String LEASE_RUN_PREFIX = "ai:lease:run:";

    /**
     * fence 键前缀（值 = 已落库的最大 epoch）。
     */
    public static final String FENCE_RUN_PREFIX = "ai:fence:run:";

    public static final String LEDGER_PREFIX = "ai:ledger:";

    /**
     * 幂等索引的 HASH 键前缀：{@code ai:idem:<runId>}。
     *
     * <p>field = {@code <runId>:<toolCallId>}，value = {@code <listIndex>|<outcome>|<code>|<executedBy>|<atMs>}。
     * <b>不复制 {@code resultText}</b>：结果正文可以很大（帧上限 64KB），索引只是"哪条台账记录"的
     * 指针；正文留在 LIST 里（{@code LINDEX} 取回原记录，O(N)，N 为索引位置），两份正文会出现"索引与台账不一致"。
     *
     * <p>同一个 HASH 还承载<b>元数据投影</b>（{@link #IDEM_META_FIELD_PREFIX}）：每个台账下标一个
     * {@code ~meta:<index>} 字段，只含 {@code name/atMs/toolCallId}。放在这里（而不是另起一个键）是刻意的：
     * 同槽（同一 HASH）、同一条 {@code IDEM_PUSH} 原子写、同 TTL、{@link #deleteRun} 同一把键删净，
     * 且不参与索引的 field 命名空间（UUID runId 不会以 {@code ~} 开头）。
     */
    public static final String IDEM_PREFIX = "ai:idem:";

    /**
     * 幂等索引 HASH 里元数据投影字段的保留前缀（{@code ~meta:<listIndex>}）。
     *
     * <p>值 = 小型 JSON {@code {"name":...,"atMs":...,"toolCallId":...}}，<b>不含 resultText</b>。
     * field 的下标与台账位置一一对应，因此投影完整时可按下标顺序还原台账的计数口径；
     * 投影不完整（写入失败 / 键被淘汰 / 值坏）时读侧回落到台账全表扫描（见 {@link #ledgerCounts}）。
     */
    public static final String IDEM_META_FIELD_PREFIX = "~meta:";

    /**
     * 心跳活动戳键前缀（T7：心跳不入归档，但活动证据必须留痕）。
     */
    public static final String BEAT_PREFIX = "ai:beat:";

    /**
     * <b>业务活动锚点</b>键前缀（R1-09）：{@code ai:activity:<runId>} = 最近一条
     * <b>非心跳</b>业务帧的 {@code atMs}（毫秒）。
     *
     * <p>与 {@link #BEAT_PREFIX} 的分工：心跳只写 {@code ai:beat}，业务帧只写 {@code ai:activity}
     * （读取侧再看事件日志尾部）—— 于是"进程还在发心跳、业务已卡死"不会被当成活轮。
     *
     * <p>键形是<b>裸前缀</b>（不带 run 会话槽 tag），与 {@code ai:beat} 同类：只进单键
     * 命令、不进 {@link #deleteRun} 的原子 {@code DEL} 族，按 session-ttl 自清。
     */
    public static final String ACTIVITY_PREFIX = "ai:activity:";

    /**
     * 活动锚点读取时探测的尾部帧数（事件 Stream 探测这么多条）。
     *
     * <p>为什么不是只读最后一条：显式 ID 落档被拒时会改用自动 ID（物理位次与 seq 不再一致），
     * 且跨实例并发出帧时 {@code atMs} 未必严格按物理序递增；尾部取 max 才能在"晚到的旧号帧"
     * 或轻微钟漂下仍拿到真实的最新活动。
     */
    static final int ACTIVITY_TAIL_PROBE = 16;

    /**
     * 事件日志的 Stream 键前缀（B23L1 批①）：{@code ai:xevents:<runId>}。
     *
     * <p>写入/读取都在 {@link RedisFrameStore}；本类只持有键名，用于"删除轮次"与
     * "挂起期 TTL 续期"两处 —— 事件日志的寿命必须与会话同规格（否则一次长时间挂起会让
     * 卡还在、回放源已过期）。
     */
    public static final String XEVENTS_PREFIX = "ai:xevents:";

    /**
     * session → 当前挂起轮的索引键前缀（T2b-D#1）：{@code ai:session:current:<sessionId>}
     * STRING（value = runId）。挂起写入、轮终态清除、TTL 对齐 {@code app.ai.session-ttl}
     * （与会话/快照同寿，进程死后索引不会先于挂起态消失），O(1) 读写。
     */
    public static final String SESSION_CURRENT_PREFIX = "ai:session:current:";

    /**
     * 会话 → 该会话全部 runId 的索引（{@code ai:session:runs:<sessionId>}，SET，TTL 与会话同寿）。
     *
     * <p>为什么要它：会话销毁要枚举"本会话的轮次"，而 {@code ai:runs} 是全局集合；
     * 只靠它就得对所有快照逐个反序列化再比对 sessionId（生产上可能是成百上千轮）。
     * 本索引负责销毁的<b>终态轮发现</b>，并与 session:active、gate/current 共同构成 purge 候选面；
     * 无全局 {@code ai:runs} 回退。首轮创建必须在<b>首笔快照之前</b>用同一原子步完成
     * SADD + 设 TTL，写不进去就 fail-closed（此时没有快照，不会留下不可发现的轮）。
     *
     * <p>生命周期：{@link #create} 用单键脚本 SADD + PEXPIRE，快照写入后的联动段
     * （{@link #afterSnapshotWrite}）再幂等补写/续期，{@link #deleteRun} SREM；
     * 空 SET 由 Redis 自动消失。
     */
    public static final String SESSION_RUNS_PREFIX = "ai:session:runs:";

    /**
     * 会话 → <b>活跃</b>轮的有序索引（{@code ZSET}，score = 最近一次活跃写入的毫秒，成员 = runId）。
     *
     * <p>为什么要它（N1）：终态后 {@link #clearSessionCurrent(String, String)} 要回指"同会话仍活跃的最新
     * 一轮"。没有本索引时只能 {@code SMEMBERS ai:session:runs:<sessionId>} 再逐个 {@link #get(String)}
     * 反序列化<b>整份快照</b> —— 每轮终态都要付 O(N) 次大 JSON 解析。本索引按更新时间倒序，正常情况下
     * 只需对队首做一次快照确认；索引成员是否真的仍活跃<b>仍以快照复读为准</b>（stale 成员摘掉后看下一名）。
     *
     * <p>生命周期：{@link #markSessionCurrent(String, String)}（RUNNING/SUSPENDED 的每次快照写与确认门
     * 心跳）写分数；终态 {@link #clearSessionCurrent(String, String)} / 回收 {@link #deleteRun(String)}
     * 摘成员；TTL 与会话同寿。<b>索引不可用或为空</b>（写失败 / 键被淘汰）⇒ 一次性回退
     * {@code SMEMBERS + 快照} 口径，命中后回填本索引。
     */
    public static final String SESSION_ACTIVE_PREFIX = "ai:session:active:";

    /**
     * 心跳帧的类型名（T7：唯一不落归档的帧类型）。
     */
    public static final String HEARTBEAT_TYPE = "heartbeat";

    /**
     * delta 帧的类型名（T3-2：与心跳同待遇，跳过归档）。
     */
    public static final String DELTA_TYPE = "delta";

    /**
     * 已发放最大业务序号的键前缀（T3-2 的续号锚点，TTL 与归档同寿）。
     */
    public static final String SEQ_PREFIX = "ai:seq:";

    /**
     * UI 恢复快照键前缀（{@code ai:uisnap:{c:<escaped-conversationId>}:<runId>}）。
     *
     * <p>与 {@code ai:run} <b>同 tag、同槽、同 TTL</b>：快照整体替换，读方只认这一份；
     * 写入与帧归档由原子落档脚本在同一次执行里完成（候选快照随帧号占位一起提交，失败不物化）。
     */
    public static final String UI_SNAPSHOT_PREFIX = "ai:uisnap:";

    /**
     * UI 快照版本键前缀（{@code ai:uiver:{c:<escaped-conversationId>}:<runId>}）。
     *
     * <p>与快照同槽同寿：CAS/fence 对账读它，避免"快照已换、版本没动"的假新鲜。
     */
    public static final String UI_SNAPSHOT_VERSION_PREFIX = "ai:uiver:";

    /**
     * 终态待转发 outbox 键（{@code ai:termout:{c:<escaped-conversationId>}:<runId>}，HASH）。
     *
     * <p>字段：{@code payload}（{@link TerminalOutbox} JSON）、{@code state}
     * （{@link TerminalOutbox#PENDING} / {@link TerminalOutbox#HISTORY_WRITTEN}）、{@code runEpoch}。
     * 与 {@code ai:run} 同 tag、同槽、同 TTL：终态提交一次 Lua 写五个键，relay 全部确认后才删除。
     */
    public static final String TERMINAL_OUTBOX_PREFIX = "ai:termout:";

    /**
     * 终态提交结果。
     */
    public enum TerminalCommitResult {

        /**
         * 五个键已原子写入。
         */
        COMMITTED,

        /**
         * 已有终态（DONE/FAILED/CANCELLED）：首个终态获胜，本次不写。
         */
        ALREADY_TERMINAL,

        /**
         * 取消先到：非取消终态不得覆盖 CANCELLED。
         */
        CANCELLED_PRIORITY,

        /**
         * fence 已推进到更高 epoch：陈旧驱动不写。
         */
        STALE_EPOCH,

        /**
         * 本实例已无续跑权（丢租 / 不可确认）：只读，不写。
         */
        READ_ONLY

    }

    /**
     * CANCELLED 同终态缺 done 的窄修复结果。
     */
    public enum TerminalRepairResult {

        /**
         * 本次创建了同一条 CANCELLED 修复 outbox（只写 UI 投影与 outbox）。
         */
        CLAIMED,

        /**
         * 已存在同身份、同终态的修复 outbox：保留原 payload/state，零写。
         */
        RESUMED,

        /**
         * 当前状态不是 CANCELLED（DONE/FAILED/非终态）：不写、不补帧。
         */
        STATE_MISMATCH,

        /**
         * outbox 已存在但不属于同一次 CANCELLED 修复：不覆盖、不补帧。
         */
        OUTBOX_CONFLICT,

        /**
         * fence 已推进到更高 epoch：陈旧驱动不写。
         */
        STALE_EPOCH,

        /**
         * 本实例已无续跑权（丢租 / 不可确认）：只读，不写。
         */
        READ_ONLY,

        /**
         * 脚本/连接失败或落定后 outbox 读不回：保留现场，交由重试。
         */
        UNAVAILABLE
    }

    /**
     * 修复结果 + 存储的 outbox；仅 CLAIMED/RESUMED 时 outbox 非空（RESUMED 以存储 payload 为准）。
     */
    public record TerminalRepair(TerminalRepairResult result, TerminalOutboxState outbox) {
    }

    /**
     * 本实例标识：区分"崩溃前的旧实例"与"续跑的新实例"。
     */
    private final String instanceId;

    private final StringRedisTemplate redis;

    private final AiProperties properties;

    /**
     * "无租约写回但 fence 已在前面"的<b>已告警</b> runId 集合（R6 节流）。
     *
     * <p>有界：超过 {@value #FENCE_AHEAD_WARNED_CAP} 个 runId 就整体清空（宁可多几条 WARN，
     * 也不让一个纯日志用途的集合无界增长）。
     */
    private final Set<String> fenceAheadWarned = ConcurrentHashMap.newKeySet();

    /**
     * "丢租/不可用 ⇒ 已拒绝推进"的告警节流（每个 runId 一条，避免逐帧逐写刷屏）。
     */
    private final Set<String> readOnlyWarned = ConcurrentHashMap.newKeySet();

    /**
     * "HELD 但 fence 已推进到更高 epoch ⇒ 已拒绝推进"的告警节流（RT-21；每个 runId 一条）。
     *
     * <p>与 {@link #fenceAheadWarned} 分开：那一个是"无租约写回的旁路观测"（plain SET 路径），
     * 本集合是"持租但续跑权已被接管"的拒写留痕，两者的处置完全不同。
     */
    private final Set<String> fenceStaleWarned = ConcurrentHashMap.newKeySet();

    private static final int FENCE_AHEAD_WARNED_CAP = 512;

    /**
     * <b>执行上下文注册表</b>（B3d-d）：{@code runId → 本实例当前驱动这一轮的上下文}。
     *
     * <p>存在的理由：执行链的写口（快照 / B1 事实 / 帧 / 工具认领 / 台账 / 结算）分布在多个
     * 协作者里，逐层透传 {@link RunExecutionContext} 只会把签名变成噪声；写门因此在<b>同一进程内</b>
     * 按 run 作用域解析已注册 claim，入口预检之后不存在"不带 claim 就绕过"的写口。
     *
     * <p><b>不是跨实例事实源</b>：claim/fence 的权威仍在 Redis；本表只在进程内回答"这一轮由谁驱动"，
     * 进程重启即空，不持久化、不参与恢复判定。注册范围严格等于一次驱动：驱动入口注册，
     * {@code finally} 用同一 token 清理。
     *
     * <p>有界：达到 {@value #EXECUTION_CONTEXT_CAP} 个活跃 run 时拒绝新注册（只清理 claim 已过期的项），
     * 不驱逐仍在驱动的上下文。活跃 run 的上下文只能由同一 claim 重入更新；不同 claim 注册直接失败，
     * 避免旧驱动借用新 claim 或新驱动覆盖仍在执行的上下文。
     */
    private final Map<String, RunExecutionContext> executionContexts = new ConcurrentHashMap<>();

    private static final int EXECUTION_CONTEXT_CAP = 512;

    /**
     * 注册（或更新）一轮的执行上下文；同一 runId + 同一 claim 重复注册以最新 turnId 为准
     * （首轮创建快照后用真实 {@code snapshot.turnId} 收敛就是这条路径）。
     *
     * @return 该 runId 之前注册的上下文（没有则 {@code null}）
     * @throws AiStateUnavailableException 已存在不同 claim 的活跃上下文，或容量已满
     */
    public RunExecutionContext registerExecutionContext(RunExecutionContext context) {
        if (context == null) {
            throw new IllegalArgumentException("run execution context is required");
        }
        synchronized (this.executionContexts) {
            RunExecutionContext existing = this.executionContexts.get(context.runId());
            if (existing != null) {
                if (!isSameClaim(existing.claimToken(), context.claimToken())) {
                    throw new AiStateUnavailableException(
                            "run execution context is owned by another claim runId=" + context.runId());
                }
                this.executionContexts.put(context.runId(), context);
                return existing;
            }
            removeExpiredExecutionContexts();
            if (CollectionUtils.size(this.executionContexts) >= EXECUTION_CONTEXT_CAP) {
                throw new AiStateUnavailableException(
                        "run execution context capacity exhausted runId=" + context.runId());
            }
            this.executionContexts.put(context.runId(), context);
            return null;
        }
    }

    /**
     * 该 run 在当前实例注册的执行上下文；没有（或 runId 为空）= {@code null}。
     */
    public RunExecutionContext contextFor(String runId) {
        return StringUtils.isBlank(runId) ? null : this.executionContexts.get(runId);
    }

    /**
     * 已注册执行上下文的 claim（没有上下文 = {@code null}）：执行链把它带进组合写门与同槽 Lua。
     */
    public ClaimToken claimFor(String runId) {
        RunExecutionContext context = contextFor(runId);
        return context == null ? null : context.claimToken();
    }

    /**
     * 清理执行上下文：只清仍由<b>同一 claim</b> 注册的那一份。
     *
     * <p>迟到的 {@code finally} 因此不会清掉接管者刚注册的新上下文（stale token 的第二拍只影响
     * 它自己那一笔写，不会让新主人失去组合写门）。
     */
    public void clearExecutionContext(String runId, ClaimToken claim) {
        if (StringUtils.isBlank(runId)) {
            return;
        }
        if (claim == null) {
            this.executionContexts.remove(runId);
            return;
        }
        this.executionContexts.computeIfPresent(runId,
                (key, current) -> isSameClaim(current.claimToken(), claim) ? null : current);
    }

    private void removeExpiredExecutionContexts() {
        Instant now = Instant.now();
        this.executionContexts.values().removeIf(context -> context.claimToken() == null
                || !context.claimToken().expiresAt().isAfter(now));
    }

    private static boolean isSameClaim(ClaimToken left, ClaimToken right) {
        return left != null && right != null
                && Objects.equals(left.ownerToken(), right.ownerToken())
                && left.fence() == right.fence();
    }

    /**
     * 上次<b>机会式</b>恢复索引对账的时刻（毫秒；Redis 容量专项 A）。
     *
     * <p>0 = 本进程还没对过账 ⇒ 第一次恢复扫描会做一拍（顺手把崩溃前留下的残留剔掉）。
     * 用 CAS 抢占"这一拍由我清"，多实例并发扫描时不会每个实例都扫一遍；创建路径不做清理。
     */
    private final AtomicLong indexPrunedAtMs = new AtomicLong();

    /**
     * {@code ai:runs} 的<b>有界节流自愈</b>状态：run 索引成员（{@code tenantId/userId/runId}）→
     * 上次补写尝试的毫秒（复审修复）。
     *
     * <h2>为什么需要它</h2>
     * 首笔 {@code create} 的 {@code SADD} 失败只 WARN；若该轮此后一直是 {@code RUNNING}（长流式回答）
     * 并中途崩溃，它就永远不在恢复发现面里 —— 只靠"创建节点补写"无法自愈。
     *
     * <h2>为什么不能退回"每次 save 都写"</h2>
     * {@code RUNNING} 的写是每帧/每拍的热路径，每次 {@code SADD} 都多一次往返。
     *
     * <h2>口径</h2>
     * <ul>
     * <li>只对<b>有记录身份</b>的轮次记账（没有记录身份的轮次拼不出索引键，也不进恢复发现面）；</li>
     * <li>同一 run 的补写尝试至少间隔 {@value #RUN_INDEX_REPAIR_INTERVAL_MS}ms；</li>
     * <li><b>有界</b>：终态写与 {@link #deleteRun} 会移除自己的条目；超过
     *     {@value #RUN_INDEX_REPAIR_CAP} 条时整体清空（宁可多补几次，也不让纯加速表无界增长）；</li>
     * <li>键是索引成员本身（含身份）：不同租户/用户的同 runId 互不挤占节流位。</li>
     * </ul>
     */
    private final java.util.concurrent.ConcurrentMap<String, Long> runIndexRepairAtMs = new ConcurrentHashMap<>();

    /**
     * 同一 run 的 {@code ai:runs} 周期补写最小间隔（60s；热路径每拍写不可接受）。
     */
    static final long RUN_INDEX_REPAIR_INTERVAL_MS = 60_000L;

    /**
     * 节流表的条数上限（只服务自愈，满了整体清空；不是业务数据）。
     */
    static final int RUN_INDEX_REPAIR_CAP = 1024;

    /**
     * 租约设施。<b>可为 null</b>：非 Spring 路径（单测、{@code InMemoryRunStore}）
     * 不提供它 —— 此时 {@code heldRunEpoch} 恒 0 ⇒ 写快照走 plain {@code SET}、
     * 认领值兜底为 {@code 0|<instanceId>}（E3 红线）。
     */
    private final LeaseService leaseService;

    /**
     * fence 写：{@code fence ≤ 本次 epoch} 才写快照并把 fence 推到该 epoch（否则 0 = 拒写）。
     */
    private static final RedisScript<Long> FENCED_SET_SCRIPT = new DefaultRedisScript<>("""
            -- LEASE_FENCE_SET
            -- CLAIM_GATE: KEYS[4]=会话 claim 键, ARGV[5]=期望值（- = 不校验）
            if ARGV[5] ~= '-' and redis.call('GET', KEYS[4]) ~= ARGV[5] then
              return 0
            end
            local fence = redis.call('GET', KEYS[2])
            if fence and tonumber(fence) > tonumber(ARGV[2]) then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[3])
            redis.call('SET', KEYS[3], ARGV[4], 'PX', ARGV[3])
            return 1
            """, Long.class);

    /**
     * <b>取消优先状态守卫</b>（无租约分支）：先读轻量状态键（{@code ai:runstate:}，缺失才解析快照原文），
     * 阻止取消态被任何<b>非取消</b>状态覆盖（不只终态：RUNNING / SUSPENDED 的写同样不得从 CANCELLED 转出）；
     * 写入时快照与状态键在<b>同一步</b>落库（同 tag、同 TTL）。
     *
     * <p>守卫从"仅 DONE"扩到 <b>DONE + FAILED</b>（三条失败出口
     * {@code fail()} / {@code emptyReply()} / {@code AiController} 环外异常共用
     * {@link #saveTerminalUnlessCancelled(RunSnapshot)}），再扩到<b>所有非取消状态</b>
     * （重跑/续跑的 RUNNING、池饱和回落的 SUSPENDED 同样不得把 {@code CANCELLED} 翻案）。
     *
     * <p><b>轻量状态键优先</b>（性能专项）：先读 {@code KEYS[2]}（{@code ai:runstate:<runId>}）——
     * 它只装一个状态串，比 cjson 解析整份快照便宜得多。只有<b>状态键缺失</b>（写失败 / 已被淘汰）
     * 才回退解析快照原文，判定口径与快照一致；两者都不可读时按"可用性优先"照常写。
     * 写入时快照与状态键在同一脚本步里落库（同 TTL），状态键因此不会与快照分叉。
     *
     * @param KEYS[1] 快照键
     * @param KEYS[2] 轻量状态键（与快照同槽）
     * @param ARGV[1] 快照 JSON
     * @param ARGV[2] TTL（毫秒）
     * @param ARGV[3] 本次要落的状态串
     */
    private static final RedisScript<Long> TERMINAL_SET_IF_NOT_CANCELLED_SCRIPT = new DefaultRedisScript<>("""
            -- TERMINAL_SET_IF_NOT_CANCELLED
            -- CLAIM_GATE: KEYS[3]=会话 claim 键, ARGV[4]=期望值（- = 不校验）
            if ARGV[4] ~= '-' and redis.call('GET', KEYS[3]) ~= ARGV[4] then
              return 0
            end
            local state = redis.call('GET', KEYS[2])
            if state == 'CANCELLED' then
              return 0
            end
            if not state then
              local current = redis.call('GET', KEYS[1])
              if current then
                local ok, snapshot = pcall(cjson.decode, current)
                -- 解不开的旧值不冒充取消态（本进程写出的快照恒为合法 JSON）：按可用性优先照常写
                if ok and type(snapshot) == 'table'
                    and (snapshot.status == 'CANCELLED' or snapshot.cancelled == true) then
                  return 0
                end
              end
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            redis.call('SET', KEYS[2], ARGV[3], 'PX', ARGV[2])
            return 1
            """, Long.class);

    /**
     * 取消优先状态守卫（持租分支）：同一原子段内同时校验原 fence 与取消态；非取消状态都走本脚本。
     *
     * <p>取消判据与无租约分支同源（{@link #TERMINAL_SET_IF_NOT_CANCELLED_SCRIPT}）：状态键优先、
     * 缺失才 cjson 解析快照；写快照的同时把状态键一并刷新（同 TTL）。
     *
     * @param KEYS[1] 快照键 / {@code KEYS[2]} fence / {@code KEYS[3]} 轻量状态键
     */
    private static final RedisScript<Long> FENCED_TERMINAL_SET_SCRIPT = new DefaultRedisScript<>("""
            -- FENCED_TERMINAL_SET
            -- CLAIM_GATE: KEYS[4]=会话 claim 键, ARGV[5]=期望值（- = 不校验）
            if ARGV[5] ~= '-' and redis.call('GET', KEYS[4]) ~= ARGV[5] then
              return 0
            end
            local fence = redis.call('GET', KEYS[2])
            if fence and tonumber(fence) > tonumber(ARGV[2]) then
              return 0
            end
            local state = redis.call('GET', KEYS[3])
            if state == 'CANCELLED' then
              return 0
            end
            if not state then
              local current = redis.call('GET', KEYS[1])
              if current then
                local ok, snapshot = pcall(cjson.decode, current)
                if ok and type(snapshot) == 'table'
                    and (snapshot.status == 'CANCELLED' or snapshot.cancelled == true) then
                  return 0
                end
              end
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[3])
            redis.call('SET', KEYS[3], ARGV[4], 'PX', ARGV[3])
            return 1
            """, Long.class);

    /**
     * <b>终态提交</b>：一次 run 槽 Lua 原子写
     * {@code ai:run}/{@code ai:runstate}/{@code ai:uisnap}/{@code ai:uiver}/{@code ai:termout}。
     *
     * <p>判据（同一脚本内，先判后写）：
     * <ol>
     * <li>fence 已推进到本次 epoch 之上 ⇒ 陈旧驱动，拒写；</li>
     * <li>当前状态已是终态 ⇒ <b>首个终态获胜</b>，不覆盖；</li>
     * <li>非取消终态不得覆盖 CANCELLED（取消优先）；</li>
     * <li>通过后写入五键（outbox 以 HASH 落 {@code payload/state/runEpoch}，初态 PENDING），并推进 fence。</li>
     * </ol>
     *
     * @param KEYS[1] 快照 / {@code KEYS[2]} 状态 / {@code KEYS[3]} UI 快照 / {@code KEYS[4]} UI 版本 /
     * {@code KEYS[5]} outbox / {@code KEYS[6]} fence
     * @param ARGV[1] 快照 JSON / {@code ARGV[2]} 状态串 / {@code ARGV[3]} TTL 毫秒 /
     * {@code ARGV[4]} UI 快照 JSON / {@code ARGV[5]} UI 版本 / {@code ARGV[6]} outbox JSON /
     * {@code ARGV[7]} runEpoch / {@code ARGV[8]} repairMode（{@code "1"} 仅限
     * {@code current=requested=CANCELLED} 的窄修复：不写快照/状态/fence，只写 UI 投影与 outbox；
     * 同身份同终态 outbox 返回 2，异 outbox 返回 4，current 不匹配返回 0）
     */
    private static final RedisScript<Long> TERMINAL_COMMIT_OUTBOX_SCRIPT = new DefaultRedisScript<>("""
            -- TERMINAL_COMMIT_OUTBOX
            local ttl = tonumber(ARGV[3])
            local state = ARGV[2]
            local epoch = tonumber(ARGV[7])
            local repairMode = tonumber(ARGV[8]) or 0
            local fence = redis.call('GET', KEYS[6])
            if fence and epoch > 0 and tonumber(fence) > epoch then
              return -1
            end
            local current = redis.call('GET', KEYS[2])
            if not current then
              local raw = redis.call('GET', KEYS[1])
              if raw then
                local ok, decoded = pcall(cjson.decode, raw)
                if ok and type(decoded) == 'table' then
                  if decoded.status == 'CANCELLED' or decoded.cancelled == true then
                    current = 'CANCELLED'
                  else
                    current = decoded.status
                  end
                end
              end
            end
            -- 窄修复：仅 current=requested=CANCELLED；不写快照/状态/fence，只写 UI 投影与 outbox。
            -- 顺序与普通提交一致：fence 在上方先判，current 在此先判，最后才看 outbox。
            if repairMode == 1 then
              if state ~= 'CANCELLED' or current ~= 'CANCELLED' then
                return 0
              end
              local existing = redis.call('HGET', KEYS[5], 'payload')
              if existing then
                local okOld, old = pcall(cjson.decode, existing)
                local okNew, new = pcall(cjson.decode, ARGV[6])
                if not okOld or not okNew or type(old) ~= 'table' or type(new) ~= 'table'
                    or old.status ~= 'CANCELLED' or new.status ~= 'CANCELLED'
                    or old.runId ~= new.runId or old.sessionId ~= new.sessionId
                    or tostring(old.tenantId) ~= tostring(new.tenantId)
                    or tostring(old.userId) ~= tostring(new.userId)
                    or tostring(old.runEpoch) ~= tostring(new.runEpoch) then
                  return 4
                end
                return 2
              end
              local previousVersion = tonumber(redis.call('GET', KEYS[4])) or 0
              if tonumber(ARGV[5]) >= previousVersion then
                redis.call('SET', KEYS[3], ARGV[4], 'PX', ttl)
                redis.call('SET', KEYS[4], ARGV[5], 'PX', ttl)
              end
              redis.call('HSET', KEYS[5], 'payload', ARGV[6], 'state', 'PENDING', 'runEpoch', ARGV[7])
              redis.call('PEXPIRE', KEYS[5], ttl)
              return 1
            end
            if current == 'DONE' or current == 'FAILED' or current == 'CANCELLED' then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ttl)
            redis.call('SET', KEYS[2], state, 'PX', ttl)
            local previousVersion = tonumber(redis.call('GET', KEYS[4])) or 0
            if tonumber(ARGV[5]) >= previousVersion then
              redis.call('SET', KEYS[3], ARGV[4], 'PX', ttl)
              redis.call('SET', KEYS[4], ARGV[5], 'PX', ttl)
            end
            redis.call('DEL', KEYS[5])
            redis.call('HSET', KEYS[5], 'payload', ARGV[6], 'state', 'PENDING', 'runEpoch', ARGV[7])
            redis.call('PEXPIRE', KEYS[5], ttl)
            if epoch > 0 then
              redis.call('SET', KEYS[6], ARGV[7], 'PX', ttl)
            end
            return 1
            """, Long.class);

    /**
     * relay 的 {@code HISTORY_WRITTEN} 推进：只在 outbox 仍存在且未推进时写，重复调用幂等。
     *
     * @param KEYS[1] outbox / {@code ARGV[1]} TTL 毫秒
     */
    private static final RedisScript<Long> TERMINAL_OUTBOX_MARK_WRITTEN_SCRIPT = new DefaultRedisScript<>("""
            -- TERMINAL_OUTBOX_MARK_WRITTEN
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return -1
            end
            if redis.call('HGET', KEYS[1], 'state') == 'HISTORY_WRITTEN' then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
              return 1
            end
            redis.call('HSET', KEYS[1], 'state', 'HISTORY_WRITTEN')
            redis.call('PEXPIRE', KEYS[1], ARGV[1])
            return 1
            """, Long.class);

    /**
     * relay 的 outbox 删除：仅当记录仍属于本 run 的 epoch 时删除（避免旧 relay 删掉新提交）。
     *
     * @param KEYS[1] outbox / ARGV[1] expected runEpoch
     */
    private static final RedisScript<Long> TERMINAL_OUTBOX_DELETE_SCRIPT = new DefaultRedisScript<>("""
            -- TERMINAL_OUTBOX_DELETE
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return 1
            end
            local epoch = redis.call('HGET', KEYS[1], 'runEpoch')
            if epoch and tonumber(epoch) ~= tonumber(ARGV[1]) then
              return 0
            end
            redis.call('DEL', KEYS[1])
            return 1
            """, Long.class);

    /**
     * 挂起 context 的原子条件写：当前快照仍是 {@code SUSPENDED}、{@code runEpoch}/{@code updatedAtMs}
     * 仍是调用方读取时的值，且原始 JSON 与本次读取逐字节一致（SHA-1）时，才替换 context。
     *
     * <p><b>为什么同时比较状态与原始版本</b>：只比较毫秒时间戳不足以区分同毫秒内的其他写；
     * 状态校验挡住同毫秒落库的 DONE/FAILED/CANCELLED，原始 JSON 哈希挡住读取与脚本执行之间的任何写
     * （包括同毫秒的 SUSPENDED 字段推进）。脚本只接受调用方从当前版本构造的 JSON，其他字段不会被
     * 更旧的视图覆盖。
     *
     * @param KEYS[1] 快照键 / {@code KEYS[2]} 轻量状态键
     * @param ARGV[1] 已替换 context 的快照 JSON / {@code ARGV[2]} 期望 runEpoch /
     * {@code ARGV[3]} 期望 updatedAtMs / {@code ARGV[4]} TTL 毫秒 /
     * {@code ARGV[5]} 原始快照 SHA-1
     */
    private static final RedisScript<Long> CONTEXT_SET_IF_SUSPENDED_SCRIPT = new DefaultRedisScript<>("""
            -- RUN_CONTEXT_CAS_IF_SUSPENDED
            local raw = redis.call('GET', KEYS[1])
            if not raw then
              return 0
            end
            if redis.sha1hex(raw) ~= ARGV[5] then
              return 0
            end
            local state = redis.call('GET', KEYS[2])
            if state == 'CANCELLED' then
              return 0
            end
            local ok, snapshot = pcall(cjson.decode, raw)
            if not ok or type(snapshot) ~= 'table' then
              return 0
            end
            if snapshot.status ~= 'SUSPENDED' then
              return 0
            end
            if tonumber(snapshot.runEpoch) ~= tonumber(ARGV[2]) then
              return 0
            end
            if tonumber(snapshot.updatedAtMs) ~= tonumber(ARGV[3]) then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[4])
            redis.call('SET', KEYS[2], 'SUSPENDED', 'PX', ARGV[4])
            return 1
            """, Long.class);

    /**
     * <b>仅当快照不存在时创建</b>（无租约分支）：恢复路径的条件写口。
     *
     * <p>为什么必须是原子步："读到不存在 ⇒ 用执行信封重建"之间若有并发创建者（另一实例刚恢复、
     * 或这一轮刚被别处重建），无条件 {@code SET} 会把那份更新的运行事实覆盖掉。存在性判定与写
     * 在同一 {@code EVAL} 内：已存在 ⇒ 0（调用方改读并发那一份），不存在 ⇒ 写并返回 1。
     *
     * <p>轻量状态键与快照同一步落库（同 TTL）：判活/取消优先读它，不必反序列化整份快照。
     *
     * @param KEYS[1] 快照键 / {@code KEYS[2]} 轻量状态键 / {@code KEYS[3]} 会话 claim 键
     * @param ARGV[1] 快照 JSON / {@code ARGV[2]} TTL / {@code ARGV[3]} 状态串 /
     * {@code ARGV[4]} 期望 claim（{@code -} = 不校验）
     */
    private static final RedisScript<Long> CREATE_IF_ABSENT_SCRIPT = new DefaultRedisScript<>("""
            -- RUN_CREATE_IF_ABSENT
            -- CLAIM_GATE: KEYS[3]=会话 claim 键, ARGV[4]=期望值（- = 不校验）
            if ARGV[4] ~= '-' and redis.call('GET', KEYS[3]) ~= ARGV[4] then
              return 0
            end
            if redis.call('EXISTS', KEYS[1]) == 1 then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            redis.call('SET', KEYS[2], ARGV[3], 'PX', ARGV[2])
            return 1
            """, Long.class);

    /**
     * 持租分支的<b>仅当不存在时创建</b>：同一原子段内先判存在性，再判 fence（陈旧 epoch 不建），
     * 创建成功才把 fence 推到本次 epoch —— fencing 语义与 {@link #FENCED_SET_SCRIPT} 一致。
     *
     * @param KEYS[1] 快照键 / {@code KEYS[2]} fence / {@code KEYS[3]} 轻量状态键 /
     * {@code KEYS[4]} 会话 claim 键
     * @param ARGV[1] 快照 JSON / {@code ARGV[2]} epoch / {@code ARGV[3]} TTL /
     * {@code ARGV[4]} 状态串 / {@code ARGV[5]} 期望 claim（{@code -} = 不校验）
     */
    private static final RedisScript<Long> FENCED_CREATE_IF_ABSENT_SCRIPT = new DefaultRedisScript<>("""
            -- RUN_FENCED_CREATE_IF_ABSENT
            -- CLAIM_GATE: KEYS[4]=会话 claim 键, ARGV[5]=期望值（- = 不校验）
            if ARGV[5] ~= '-' and redis.call('GET', KEYS[4]) ~= ARGV[5] then
              return 0
            end
            if redis.call('EXISTS', KEYS[1]) == 1 then
              return 0
            end
            local fence = redis.call('GET', KEYS[2])
            if fence and tonumber(fence) > tonumber(ARGV[2]) then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[3])
            redis.call('SET', KEYS[3], ARGV[4], 'PX', ARGV[3])
            return 1
            """, Long.class);

    private static final RedisScript<List> DECIDE_PENDING_SCRIPT = new DefaultRedisScript<>("""
            -- DECIDE_PENDING: decided guard 与完整 pending 同槽原子写
            -- KEYS: pending, decided, claim, 会话claim
            -- ARGV: field, fullPendingJson, decidedValue, ttlMs, expectedGuard,
            --       expectedClaimedEpoch, expectedClaimantId, expectedExecutionToken, 期望会话claim
            local field = ARGV[1]
            if ARGV[9] ~= '-' and redis.call('GET', KEYS[4]) ~= ARGV[9] then return {0, '', 'CLAIM_LOST'} end
            local raw = redis.call('HGET', KEYS[1], field)
            if not raw then return {0, '', 'MISSING'} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, '', 'BAD_PENDING'} end
            if obj['status'] ~= 'PENDING' then return {0, '', 'CONFLICT_STATUS'} end
            local requested = ARGV[3]:match('^([^|]+)') or ''
            local prev = redis.call('HGET', KEYS[2], field)
            local repair = ARGV[5] ~= '' and prev == ARGV[5] and requested == (prev:match('^([^|]+)') or '')
            if prev and not repair then return {0, prev, 'CONFLICT_DECIDED'} end
            if not prev and ARGV[5] ~= '' then return {0, '', 'CONFLICT_DECIDED'} end
            -- 认领者交回前端结果：唯一可绕过 claim 证据的分支。只有认领三元组与 claim 值、条目字段
            -- 全部精确一致且条目仍未结算时才放行；人工审批/拒绝/超时/取消/重复结果仍走下面的证据保护。
            local expectedEpoch = ARGV[6] or ''
            local expectedClaimant = ARGV[7] or ''
            local expectedToken = ARGV[8] or ''
            if requested == 'FRONTEND_RESULT' and expectedEpoch ~= '' and expectedClaimant ~= ''
                and expectedToken ~= '' then
              local unclaimed = obj['executed'] ~= true and (tonumber(obj['executedAtMs']) or 0) == 0
                  and not (type(obj['resultText']) == 'string' and obj['resultText'] ~= '')
              if not unclaimed then return {0, prev or '', 'CONFLICT_STATUS'} end
              local claimValue = expectedEpoch .. '|' .. expectedClaimant .. '|' .. expectedToken
              if obj['kind'] ~= 'FRONTEND' or tonumber(obj['claimedEpoch']) ~= tonumber(expectedEpoch)
                  or tostring(obj['claimantId']) ~= expectedClaimant
                  or tostring(obj['executionToken']) ~= expectedToken
                  or redis.call('HGET', KEYS[3], field) ~= claimValue then
                return {0, prev or '', 'CONFLICT_CLAIMED'}
              end
            else
              local evidence = obj['executed'] == true or (tonumber(obj['claimedAtMs']) or 0) > 0
                  or (tonumber(obj['claimedEpoch']) or 0) > 0 or (tonumber(obj['executedAtMs']) or 0) > 0
              if obj['executedBy'] and obj['executedBy'] ~= cjson.null then evidence = true end
              if redis.call('HEXISTS', KEYS[3], field) == 1 or evidence then
                return {0, prev or '', 'CONFLICT_CLAIMED'}
              end
            end
            redis.call('HSET', KEYS[1], field, ARGV[2])
            if not repair then redis.call('HSET', KEYS[2], field, ARGV[3]) end
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            redis.call('PEXPIRE', KEYS[2], ARGV[4])
            redis.call('PEXPIRE', KEYS[3], ARGV[4])
            return {1, repair and prev or ARGV[3], repair and 'REPAIRED' or 'APPLIED'}
            """, List.class);

    private static final RedisScript<List> CLAIM_EXECUTION_SCRIPT = new DefaultRedisScript<>("""
            -- CLAIM_EXECUTION: 取消、fence、状态、claim 与完整 pending 原子推进
            -- KEYS: claim, pending, fence, cancel, 会话claim
            -- ARGV: field, epoch, instance, claimedAtMs, ttlMs, 期望会话claim（- = 不校验）
            local field = ARGV[1]
            local epoch = tonumber(ARGV[2]) or 0
            local fence = tonumber(redis.call('GET', KEYS[3]) or '0') or 0
            if ARGV[6] ~= '-' and redis.call('GET', KEYS[5]) ~= ARGV[6] then return {0, 'CLAIM_LOST', fence} end
            if epoch > 0 and fence > epoch then return {0, 'STALE_EPOCH', fence} end
            if redis.call('EXISTS', KEYS[4]) == 1 then return {0, 'CANCELLED', fence} end
            local raw = redis.call('HGET', KEYS[2], field)
            if not raw then return {0, 'MISSING', fence} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING', fence} end
            local status = obj['status']
            if status ~= 'APPROVED' and status ~= 'PENDING' and status ~= 'EXECUTED' then
              return {0, 'CONFLICT_STATUS', fence}
            end
            local evidence = obj['executed'] == true or (tonumber(obj['claimedAtMs']) or 0) > 0
                or (tonumber(obj['claimedEpoch']) or 0) > 0 or (tonumber(obj['executedAtMs']) or 0) > 0
            if obj['executedBy'] and obj['executedBy'] ~= cjson.null then evidence = true end
            if evidence or redis.call('HEXISTS', KEYS[1], field) == 1 then
              return {0, 'ALREADY_CLAIMED', fence}
            end
            obj['claimedAtMs'] = tonumber(ARGV[4])
            obj['claimedEpoch'] = epoch
            obj['executed'] = true
            obj['executedBy'] = ARGV[3]
            redis.call('HSET', KEYS[1], field, tostring(epoch) .. '|' .. ARGV[3])
            redis.call('HSET', KEYS[2], field, cjson.encode(obj))
            redis.call('PEXPIRE', KEYS[1], ARGV[5])
            redis.call('PEXPIRE', KEYS[2], ARGV[5])
            return {1, 'WON', fence}
            """, List.class);

    /**
     * 前端结局/超时的 continuation 认领（跨实例唯一）：只接受 FRONTEND_RESULT/FRONTEND_CANCELLED/TIMEOUT，
     * 且 continuationId 为空或已超过 {@link #CONTINUATION_STALE_MS}；写认领并刷新 pending TTL。
     * started 存在返回 STARTED；started 空但 driven 非空按数据异常拒绝。
     * <p>KEYS：pending、会话 claim；ARGV：field、dispatchId、nowMs、ttlMs、staleMs、期望会话 claim（{@code -} = 不校验）。
     */
    private static final RedisScript<List> CLAIM_CONTINUATION_SCRIPT = new DefaultRedisScript<>("""
            -- CONTINUATION_CLAIM: frontend 结局/超时的跨实例唯一 continuation 认领
            local field = ARGV[1]
            if ARGV[6] ~= '-' and redis.call('GET', KEYS[2]) ~= ARGV[6] then return {0, 'CLAIM_LOST'} end
            local raw = redis.call('HGET', KEYS[1], field)
            if not raw then return {0, 'MISSING'} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING'} end
            local status = obj['status']
            if status ~= 'FRONTEND_RESULT' and status ~= 'FRONTEND_CANCELLED' and status ~= 'TIMEOUT' then
              return {0, 'NOT_CONSUMABLE'}
            end
            local consumed = obj['continuationConsumedId']
            if consumed ~= nil and consumed ~= cjson.null and consumed ~= '' then return {0, 'CONSUMED'} end
            local started = obj['continuationStartedId']
            if started ~= nil and started ~= cjson.null and started ~= '' then return {0, 'STARTED'} end
            local driven = obj['continuationDrivenId']
            if driven ~= nil and driven ~= cjson.null and driven ~= '' then return {0, 'DRIVEN_WITHOUT_STARTED'} end
            local cid = obj['continuationId']
            local at = tonumber(obj['continuationAtMs']) or 0
            if cid ~= nil and cid ~= cjson.null and cid ~= '' then
              if (tonumber(ARGV[3]) - at) < tonumber(ARGV[5]) then return {0, 'ALREADY_CLAIMED'} end
            end
            obj['continuationId'] = ARGV[2]
            obj['continuationAtMs'] = tonumber(ARGV[3])
            redis.call('HSET', KEYS[1], field, cjson.encode(obj))
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            return {1, 'WON'}
            """, List.class);

    /**
     * 释放 continuation 认领：仅当持久化 continuationId 仍等于本 dispatchId 且尚未 started/driven 时清除。
     * <p>KEYS：pending；ARGV：field、dispatchId、ttlMs。
     */
    private static final RedisScript<List> RELEASE_CONTINUATION_SCRIPT = new DefaultRedisScript<>("""
            -- CONTINUATION_RELEASE: 只释放本 dispatchId 的认领
            local raw = redis.call('HGET', KEYS[1], ARGV[1])
            if not raw then return {0, 'MISSING'} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING'} end
            local started = obj['continuationStartedId']
            if started ~= nil and started ~= cjson.null and started ~= '' then return {0, 'STARTED'} end
            local driven = obj['continuationDrivenId']
            if driven ~= nil and driven ~= cjson.null and driven ~= '' then return {0, 'DRIVEN'} end
            if tostring(obj['continuationId']) ~= ARGV[2] then return {0, 'NOT_OWNER'} end
            obj['continuationId'] = cjson.null
            obj['continuationAtMs'] = 0
            redis.call('HSET', KEYS[1], ARGV[1], cjson.encode(obj))
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return {1, 'RELEASED'}
            """, List.class);

    /**
     * 按 dispatchId 原子写“已消费”事实：必须满足 started == dispatch 且 driven == dispatch 且尚未消费；
     * 已由本 dispatch 消费时幂等成功，已由他人消费时拒绝（不覆盖）。释放脚本不清除该事实。
     * <p>KEYS：pending；ARGV：field、dispatchId、nowMs、ttlMs。
     */
    private static final RedisScript<List> CONSUME_CONTINUATION_SCRIPT = new DefaultRedisScript<>("""
            -- CONTINUATION_CONSUME: 按 dispatchId 原子写永久 consumed 事实
            local raw = redis.call('HGET', KEYS[1], ARGV[1])
            if not raw then return {0, 'MISSING'} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING'} end
            local consumed = obj['continuationConsumedId']
            if consumed ~= nil and consumed ~= cjson.null and consumed ~= '' then
              if tostring(consumed) == ARGV[2] then return {1, 'ALREADY_CONSUMED'} end
              return {0, 'CONSUMED_BY_OTHER'}
            end
            local started = obj['continuationStartedId']
            if started == nil or started == cjson.null or started == '' or tostring(started) ~= ARGV[2] then
              return {0, 'NOT_OWNER'}
            end
            local driven = obj['continuationDrivenId']
            if driven == nil or driven == cjson.null or driven == '' or tostring(driven) ~= ARGV[2] then
              return {0, 'NOT_DRIVEN'}
            end
            obj['continuationConsumedId'] = ARGV[2]
            obj['continuationConsumedAtMs'] = tonumber(ARGV[3])
            redis.call('HSET', KEYS[1], ARGV[1], cjson.encode(obj))
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            return {1, 'CONSUMED'}
            """, List.class);

    /**
     * 一次性 drive started 门：对本次实际赢得的全部 toolCallIds，在同一 pending HASH 内原子校验后统一写入。
     * 任一条缺失/损坏/非可消费状态/已他人 started/已他人 consumed/活跃认领不属于本 dispatch，
     * 或数据异常（started 空 driven 非空、同 dispatch started 但 driven 异主），则整批不写。
     * 同 dispatch 重复写幂等成功。KEYS：pending、会话 claim；
     * ARGV：dispatchId、nowMs、ttlMs、期望会话 claim（{@code -} = 不校验）、toolCallId...
     */
    private static final RedisScript<List> START_CONTINUATION_SCRIPT = new DefaultRedisScript<>("""
            -- CONTINUATION_START: 一次性 drive started 门，整批校验通过后统一写
            local dispatchId = ARGV[1]
            local nowMs = tonumber(ARGV[2])
            local ttl = ARGV[3]
            if ARGV[4] ~= '-' and redis.call('GET', KEYS[2]) ~= ARGV[4] then return {0, 'CLAIM_LOST', ''} end
            local updates = {}
            for i = 5, #ARGV do
              local field = ARGV[i]
              local raw = redis.call('HGET', KEYS[1], field)
              if not raw then return {0, 'MISSING', field} end
              local ok, obj = pcall(cjson.decode, raw)
              if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING', field} end
              local status = obj['status']
              if status ~= 'FRONTEND_RESULT' and status ~= 'FRONTEND_CANCELLED' and status ~= 'TIMEOUT' then
                return {0, 'NOT_CONSUMABLE', field}
              end
              local consumed = obj['continuationConsumedId']
              if consumed ~= nil and consumed ~= cjson.null and consumed ~= '' then
                if tostring(consumed) ~= dispatchId then return {0, 'CONSUMED_BY_OTHER', field} end
              else
                local started = obj['continuationStartedId']
                if started ~= nil and started ~= cjson.null and started ~= '' then
                  if tostring(started) ~= dispatchId then return {0, 'STARTED_BY_OTHER', field} end
                  local driven = obj['continuationDrivenId']
                  if driven ~= nil and driven ~= cjson.null and driven ~= '' and tostring(driven) ~= dispatchId then
                    return {0, 'DRIVEN_BY_OTHER', field}
                  end
                else
                  local driven = obj['continuationDrivenId']
                  if driven ~= nil and driven ~= cjson.null and driven ~= '' then
                    return {0, 'DRIVEN_WITHOUT_STARTED', field}
                  end
                  if tostring(obj['continuationId']) ~= dispatchId then return {0, 'NOT_OWNER', field} end
                  obj['continuationStartedId'] = dispatchId
                  obj['continuationStartedAtMs'] = nowMs
                  updates[#updates + 1] = {field, cjson.encode(obj)}
                end
              end
            end
            for _, update in ipairs(updates) do
              redis.call('HSET', KEYS[1], update[1], update[2])
            end
            redis.call('PEXPIRE', KEYS[1], ttl)
            return {1, 'STARTED', ''}
            """, List.class);

    /**
     * drive driven 门：对本次实际赢得且 drive 已返回 CONTINUED/PARKED 的全部 toolCallIds，
     * 在同一 pending HASH 内原子校验后统一写 continuationDrivenId。
     * 任一条缺失/损坏/非可消费状态/已 consumed/started 为空/started 异主/driven 异主则整批不写；
     * 同 dispatch 重复写幂等成功。KEYS：pending、会话 claim；
     * ARGV：dispatchId、nowMs、ttlMs、期望会话 claim（{@code -} = 不校验）、toolCallId...
     */
    private static final RedisScript<List> MARK_CONTINUATION_DRIVEN_SCRIPT = new DefaultRedisScript<>("""
            -- CONTINUATION_DRIVEN: 真实 drive 成功后的 driven 持久事实，整批校验通过后统一写
            local dispatchId = ARGV[1]
            local ttl = ARGV[3]
            if ARGV[4] ~= '-' and redis.call('GET', KEYS[2]) ~= ARGV[4] then return {0, 'CLAIM_LOST', ''} end
            local updates = {}
            for i = 5, #ARGV do
              local field = ARGV[i]
              local raw = redis.call('HGET', KEYS[1], field)
              if not raw then return {0, 'MISSING', field} end
              local ok, obj = pcall(cjson.decode, raw)
              if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING', field} end
              local status = obj['status']
              if status ~= 'FRONTEND_RESULT' and status ~= 'FRONTEND_CANCELLED' and status ~= 'TIMEOUT' then
                return {0, 'NOT_CONSUMABLE', field}
              end
              local consumed = obj['continuationConsumedId']
              if consumed ~= nil and consumed ~= cjson.null and consumed ~= '' then
                return {0, 'CONSUMED', field}
              end
              local started = obj['continuationStartedId']
              if started == nil or started == cjson.null or started == '' then
                return {0, 'NOT_STARTED', field}
              end
              if tostring(started) ~= dispatchId then return {0, 'NOT_OWNER', field} end
              local driven = obj['continuationDrivenId']
              if driven ~= nil and driven ~= cjson.null and driven ~= '' then
                if tostring(driven) ~= dispatchId then return {0, 'DRIVEN_BY_OTHER', field} end
              else
                obj['continuationDrivenId'] = dispatchId
                updates[#updates + 1] = {field, cjson.encode(obj)}
              end
            end
            for _, update in ipairs(updates) do
              redis.call('HSET', KEYS[1], update[1], update[2])
            end
            redis.call('PEXPIRE', KEYS[1], ttl)
            return {1, 'DRIVEN', ''}
            """, List.class);

    /**
     * <b>前端执行令牌换发</b>（reissue 专用，{@code EVAL}；同槽）。
     *
     * <p>{@code KEYS}：pending / uisnap / uiver / cancel / fence / run。
     * {@code ARGV}：[field, 新令牌, 期望 uiver（{@code -} = 键必须不存在）, 新版本, ttlMs, 调用方 runEpoch,
     * 新快照 JSON（空串 = 无快照不写）]。
     * 只有"run 仍 SUSPENDED 且 epoch 一致、未取消、未越过 fence、仍是 PENDING、前端通道、非 HITL、
     * 未认领未执行"的条目才换发；换发、快照替换与版本推进在同一段脚本里完成。
     *
     * <p><b>快照由 Java 侧用 Jackson 生成</b>：Lua 的 {@code cjson} 无法区分"空数组"和"空对象"
     * （本机探针确认无 {@code cjson.empty_array}，{@code __jsontype} 也被忽略），由 Lua 重写快照会把
     * {@code parts: []} 变成 {@code {}}，下一帧 hydrate 直接失败。因此这里只在 Java 生成好的 JSON 上做
     * <b>版本 CAS</b>（{@code uiver} 与调用方读到的值一致才写），不在 Lua 里重新编码快照。
     *
     * <p>返回值 {@code {minted, 结果码, 版本}}；版本是换发后的当前版本（失败时是实际读到的版本）。
     */
    private static final RedisScript<List> MINT_FRONTEND_TOKEN_SCRIPT = new DefaultRedisScript<>("""
            -- MINT_FRONTEND_TOKEN: 只给可自动执行且未认领的前端条目换发令牌，快照版本 CAS 同槽推进
            -- KEYS: pending, uisnap, uiver, cancel, fence, run
            -- ARGV: field, token, expectedUiver, nextVersion, ttlMs, runEpoch, snapshotJson
            local field = ARGV[1]
            local token = ARGV[2]
            local expectedRaw = ARGV[3]
            local nextVersion = tonumber(ARGV[4]) or 0
            local ttl = tonumber(ARGV[5]) or 1
            local reqEpoch = tonumber(ARGV[6]) or 0
            local snapJson = ARGV[7] or ''
            local fence = tonumber(redis.call('GET', KEYS[5]) or '0') or 0
            if fence > 0 and reqEpoch < fence then return {0, 'STALE', 0} end
            if redis.call('EXISTS', KEYS[4]) == 1 then return {0, 'CANCELLED', 0} end
            local runRaw = redis.call('GET', KEYS[6])
            if not runRaw then return {0, 'STATE_UNAVAILABLE', 0} end
            local okRun, run = pcall(cjson.decode, runRaw)
            if not okRun or type(run) ~= 'table' then return {0, 'STATE_UNAVAILABLE', 0} end
            local runStatus = run['status']
            if runStatus == 'CANCELLED' then return {0, 'CANCELLED', 0} end
            if (tonumber(run['runEpoch']) or 0) ~= reqEpoch then return {0, 'STALE', 0} end
            if runStatus ~= 'SUSPENDED' then return {0, 'CONFLICT_STATUS', 0} end
            local verRaw = redis.call('GET', KEYS[3])
            if expectedRaw == '-' then
              if verRaw then return {0, 'STALE', tonumber(verRaw) or 0} end
            elseif not verRaw or (tonumber(verRaw) or 0) ~= (tonumber(expectedRaw) or 0) then
              return {0, 'STALE', tonumber(verRaw or '0') or 0}
            end
            -- 复用上面已读到的 uiver：失败分支必须回三元组，不能返回 nil（会截断表尾、被 Java 当成状态不可用）。
            local currentVersion = tonumber(verRaw or '0') or 0
            local raw = redis.call('HGET', KEYS[1], field)
            if not raw then return {0, 'MISSING', currentVersion} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING', currentVersion} end
            if obj['status'] ~= 'PENDING' then return {0, 'CONFLICT_STATUS', currentVersion} end
            if obj['kind'] ~= 'FRONTEND' then return {0, 'CONFLICT_KIND', currentVersion} end
            if obj['hitl'] == true then return {0, 'CONFLICT_HITL', currentVersion} end
            if obj['executed'] == true or (tonumber(obj['claimedAtMs']) or 0) > 0
                or (tonumber(obj['claimedEpoch']) or 0) > 0 or (tonumber(obj['executedAtMs']) or 0) > 0 then
              return {0, 'CONFLICT_CLAIMED', currentVersion}
            end
            if obj['executedBy'] and obj['executedBy'] ~= cjson.null then
              return {0, 'CONFLICT_CLAIMED', currentVersion}
            end
            if obj['claimantId'] and obj['claimantId'] ~= cjson.null then
              return {0, 'CONFLICT_CLAIMED', currentVersion}
            end
            if type(obj['resultText']) == 'string' and obj['resultText'] ~= '' then
              return {0, 'CONFLICT_RESULT', currentVersion}
            end
            obj['executionToken'] = token
            redis.call('HSET', KEYS[1], field, cjson.encode(obj))
            redis.call('PEXPIRE', KEYS[1], ttl)
            if nextVersion > 0 then
              if snapJson ~= '' then redis.call('SET', KEYS[2], snapJson, 'PX', ttl) end
              redis.call('SET', KEYS[3], string.format('%.0f', nextVersion), 'PX', ttl)
            end
            return {1, 'MINTED', nextVersion}
            """, List.class);

    /**
     * <b>前端工具执行认领</b>（{@code EVAL}；同槽）：身份、epoch、fence、未认领与快照同槽原子推进。
     *
     * <p>{@code KEYS}：claim / pending / fence / cancel / run / uisnap / uiver。
     * {@code ARGV}：[field, runEpoch, claimantId, token, instanceId, nowMs, ttlMs,
     * 期望 uiver（{@code -} = 键必须不存在）, 新版本, 新快照 JSON（空串 = 不写）]。
     * 认领值是 {@code <epoch>|<claimantId>|<token>}：令牌证明"哪一版请求帧"，claimant 证明"哪个执行者"。
     * 快照由 Java 侧用 Jackson 生成（保留空数组类型），脚本只做版本 CAS 与整文档替换。
     *
     * <p><b>为什么必须是一段脚本</b>：多页签同时到达时，"读到未认领"与"写下认领"之间若有缝隙，
     * 两个页签都会执行一次有副作用的浏览器动作。只有 Redis 串行执行能把"检查 + 写入认领 +
     * 推进快照版本"收成一个不可分割的结论，于是<b>全集群只有一个 WON</b>。
     *
     * <p><b>显式非自动认领</b>：{@code executed} 保持 false（真正执行在前端，后端只记认领事实）；
     * 认领后崩溃不会自动解认领 —— 同令牌重试返回 WON（幂等），异令牌一律 LOST。
     */
    private static final RedisScript<List> CLAIM_FRONTEND_EXECUTION_SCRIPT = new DefaultRedisScript<>("""
            -- CLAIM_FRONTEND_EXECUTION: 身份/epoch/fence/令牌/未认领 -> claim + pending + 快照版本同槽
            -- KEYS: claim, pending, fence, cancel, run, uisnap, uiver
            -- ARGV: field, runEpoch, claimantId, token, instanceId, nowMs, ttlMs,
            --       expectedUiver('-'-absent), nextVersion, snapshotJson(''-不写)
            local field = ARGV[1]
            local reqEpoch = tonumber(ARGV[2]) or 0
            local claimant = ARGV[3]
            local token = ARGV[4]
            local instance = ARGV[5]
            local nowMs = ARGV[6]
            local ttl = tonumber(ARGV[7]) or 1
            local expectedRaw = ARGV[8]
            local nextVersion = tonumber(ARGV[9]) or 0
            local snapJson = ARGV[10] or ''
            if claimant == '' then return {0, 'LOST', 0, 0} end
            local fence = tonumber(redis.call('GET', KEYS[3]) or '0') or 0
            if fence > 0 and reqEpoch < fence then return {0, 'STALE', fence, 0} end
            if redis.call('EXISTS', KEYS[4]) == 1 then return {0, 'CANCELLED', fence, 0} end
            local runRaw = redis.call('GET', KEYS[5])
            if not runRaw then return {0, 'LOST', fence, 0} end
            local okRun, run = pcall(cjson.decode, runRaw)
            if not okRun or type(run) ~= 'table' then return {0, 'LOST', fence, 0} end
            local runEpoch = tonumber(run['runEpoch']) or 0
            local runStatus = run['status']
            if runStatus == 'CANCELLED' then return {0, 'CANCELLED', fence, 0} end
            if runEpoch ~= reqEpoch then return {0, 'STALE', fence, 0} end
            if runStatus ~= 'SUSPENDED' then return {0, 'LOST_STATUS', fence, 0} end
            local raw = redis.call('HGET', KEYS[2], field)
            if not raw then return {0, 'LOST_MISSING', fence, 0} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'LOST_BAD', fence, 0} end
            local claimValue = string.format('%.0f', reqEpoch) .. '|' .. claimant .. '|' .. token
            local existing = redis.call('HGET', KEYS[1], field)
            if existing then
              -- 同一令牌可能被多个页签持有：只有写下这条认领的 claimant 才能幂等重复 WON。
              if existing ~= claimValue then return {0, 'LOST_OTHER_CLAIMANT', fence, 0} end
              -- 已结算（有结果或已执行）的条目不再授予执行许可，哪怕认领者没变。
              if obj['status'] ~= 'PENDING' then return {0, 'LOST_SETTLED', fence, 0} end
              if obj['executed'] == true or (tonumber(obj['executedAtMs']) or 0) > 0
                  or (type(obj['resultText']) == 'string' and obj['resultText'] ~= '') then
                return {0, 'LOST_SETTLED', fence, 0}
              end
              return {1, 'WON', fence, tonumber(redis.call('GET', KEYS[7]) or '0') or 0}
            end
            -- 快照由 Java 侧生成（保留空数组 JSON 类型），这里只做 uiver 版本 CAS + 整文档替换。
            local verRaw = redis.call('GET', KEYS[7])
            if expectedRaw == '-' then
              if verRaw then return {0, 'STALE', fence, 0} end
            elseif not verRaw or (tonumber(verRaw) or 0) ~= (tonumber(expectedRaw) or 0) then
              return {0, 'STALE', fence, tonumber(verRaw or '0') or 0}
            end
            if obj['status'] ~= 'PENDING' then return {0, 'LOST_PENDING', fence, 0} end
            if obj['kind'] ~= 'FRONTEND' then return {0, 'LOST_KIND', fence, 0} end
            if obj['hitl'] == true then return {0, 'LOST_HITL', fence, 0} end
            local currentToken = obj['executionToken']
            if type(currentToken) ~= 'string' or currentToken == '' or currentToken ~= token then
              return {0, 'STALE', fence, 0}
            end
            if obj['executed'] == true or (tonumber(obj['claimedAtMs']) or 0) > 0
                or (tonumber(obj['claimedEpoch']) or 0) > 0 or (tonumber(obj['executedAtMs']) or 0) > 0 then
              return {0, 'LOST_EVIDENCE', fence, 0}
            end
            if obj['executedBy'] and obj['executedBy'] ~= cjson.null then
              return {0, 'LOST_EXECUTEDBY', fence, 0}
            end
            if obj['claimantId'] and obj['claimantId'] ~= cjson.null then
              return {0, 'LOST_CLAIMANT', fence, 0}
            end
            obj['claimedAtMs'] = tonumber(nowMs)
            obj['claimedEpoch'] = reqEpoch
            obj['claimantId'] = claimant
            obj['executedBy'] = instance
            obj['executed'] = false
            redis.call('HSET', KEYS[2], field, cjson.encode(obj))
            redis.call('HSET', KEYS[1], field, claimValue)
            redis.call('PEXPIRE', KEYS[2], ttl)
            redis.call('PEXPIRE', KEYS[1], ttl)
            if nextVersion > 0 then
              if snapJson ~= '' then redis.call('SET', KEYS[6], snapJson, 'PX', ttl) end
              redis.call('SET', KEYS[7], string.format('%.0f', nextVersion), 'PX', ttl)
            end
            return {1, 'WON', fence, nextVersion}
            """, List.class);

    private static final RedisScript<List> CANCEL_PENDING_SCRIPT = new DefaultRedisScript<>("""
            -- CANCEL_PENDING: 只允许原 epoch 内未认领未执行的 PENDING/APPROVED 收敛为取消
            -- KEYS: pending, decided, claim, fence
            -- ARGV: field, fullPendingJson, decidedValue, ttlMs, expectedEpoch
            local field = ARGV[1]
            local epoch = tonumber(ARGV[5]) or 0
            local fence = tonumber(redis.call('GET', KEYS[4]) or '0') or 0
            if epoch > 0 and fence > epoch then return {0, 'STALE_EPOCH'} end
            local raw = redis.call('HGET', KEYS[1], field)
            if not raw then return {0, 'MISSING'} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING'} end
            local status = obj['status']
            if status ~= 'PENDING' and status ~= 'APPROVED' then return {0, 'CONFLICT_STATUS'} end
            -- 前端条目：认领只证明"某个页签拿到了执行权"，副作用发生在前端、结果尚未回灌。
            -- 只要 executed=false、无执行完成时刻、无结果文本，用户取消就能收敛为 CANCELLED，
            -- 不必等整键 TTL；认领事实（ai:claim / claimantId）原样保留，绝不自动解认领重跑。
            local frontendNotExecuted = obj['kind'] == 'FRONTEND' and obj['executed'] ~= true
                and (tonumber(obj['executedAtMs']) or 0) == 0
                and (type(obj['resultText']) ~= 'string' or obj['resultText'] == '')
            if not frontendNotExecuted then
              if redis.call('HEXISTS', KEYS[3], field) == 1 then return {0, 'CONFLICT_CLAIMED'} end
              local evidence = obj['executed'] == true or (tonumber(obj['claimedAtMs']) or 0) > 0
                  or (tonumber(obj['claimedEpoch']) or 0) > 0 or (tonumber(obj['executedAtMs']) or 0) > 0
              if obj['executedBy'] and obj['executedBy'] ~= cjson.null then evidence = true end
              if obj['claimantId'] and obj['claimantId'] ~= cjson.null then evidence = true end
              if evidence then return {0, 'CONFLICT_CLAIMED'} end
            end
            local prev = redis.call('HGET', KEYS[2], field)
            if prev and (status == 'PENDING' or prev:match('^([^|]+)') ~= 'APPROVED') then
              return {0, 'CONFLICT_DECIDED'}
            end
            redis.call('HSET', KEYS[1], field, ARGV[2])
            redis.call('HSET', KEYS[2], field, ARGV[3])
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            redis.call('PEXPIRE', KEYS[2], ARGV[4])
            redis.call('PEXPIRE', KEYS[3], ARGV[4])
            return {1, 'CANCELLED'}
            """, List.class);

    /**
     * 待决条目写入的<b>同槽原子步</b>：会话 claim 校验与 {@code HSET + PEXPIRE} 在同一段脚本里。
     *
     * <p>为什么不能先 {@code HSET} 再 {@code EXPIRE}：两次往返之间丢包或崩溃会留下<b>没有 TTL</b> 的
     * 待决 HASH（永久 Redis 数据）；夹在中间的 claim 校验也会让"预检通过、Lua 前被接管"的写落进去。
     *
     * @param KEYS[1] 待决 HASH 键 / {@code KEYS[2]} 会话 claim 键
     * @param ARGV[1] toolCallId / {@code ARGV[2]} 条目 JSON / {@code ARGV[3]} TTL 毫秒 /
     * {@code ARGV[4]} 期望 claim（{@code -} = 不校验）
     * @return 1 = 已写；0 = claim 已失效（调用方按不可用失败关闭）
     */
    private static final RedisScript<Long> PENDING_PUT_CLAIM_SCRIPT = new DefaultRedisScript<>("""
            -- PENDING_PUT_CLAIM
            -- CLAIM_GATE: KEYS[2]=会话 claim 键, ARGV[4]=期望值（- = 不校验）
            if ARGV[4] ~= '-' and redis.call('GET', KEYS[2]) ~= ARGV[4] then
              return 0
            end
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    private static final RedisScript<List> COMPLETE_EXECUTION_SCRIPT = new DefaultRedisScript<>("""
            -- COMPLETE_EXECUTION: 执行回写必须匹配 claim 与 epoch
            -- KEYS: pending, claim, fence, 会话claim
            -- ARGV: field, expectedClaim, fullPendingJson, ttlMs, expectedEpoch, 期望会话claim
            -- CLAIM_GATE: KEYS[4]=会话 claim 键, ARGV[6]=期望值（- = 不校验）
            local field = ARGV[1]
            local epoch = tonumber(ARGV[5]) or 0
            if ARGV[6] ~= '-' and redis.call('GET', KEYS[4]) ~= ARGV[6] then return {0, 'CLAIM_LOST'} end
            local fence = tonumber(redis.call('GET', KEYS[3]) or '0') or 0
            if epoch > 0 and fence > epoch then return {0, 'STALE_EPOCH'} end
            if redis.call('HGET', KEYS[2], field) ~= ARGV[2] then return {0, 'CONFLICT_CLAIMED'} end
            local raw = redis.call('HGET', KEYS[1], field)
            if not raw then return {0, 'MISSING'} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING'} end
            local status = obj['status']
            if status ~= 'APPROVED' and status ~= 'PENDING' and status ~= 'EXECUTED' then
              return {0, 'CONFLICT_STATUS'}
            end
            redis.call('HSET', KEYS[1], field, ARGV[3])
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            redis.call('PEXPIRE', KEYS[2], ARGV[4])
            return {1, 'APPLIED'}
            """, List.class);

    private static final RedisScript<List> COMPLETE_EXECUTION_WITH_LEDGER_SCRIPT = new DefaultRedisScript<>("""
            -- COMPLETE_EXECUTION_WITH_LEDGER: 取消条件、完成态、台账与幂等索引原子推进
            -- KEYS: pending, claim, fence, ledger, idem, cancel, 会话claim
            -- ARGV: field, expectedClaim, fullPendingJson, ttlMs, expectedEpoch,
            --       ledgerJson, idemField, indexTail, metaPrefix, metaJson, respectCancel, 期望会话claim
            local field = ARGV[1]
            local epoch = tonumber(ARGV[5]) or 0
            if ARGV[12] ~= '-' and redis.call('GET', KEYS[7]) ~= ARGV[12] then return {0, 'CLAIM_LOST'} end
            local fence = tonumber(redis.call('GET', KEYS[3]) or '0') or 0
            if epoch > 0 and fence > epoch then return {0, 'STALE_EPOCH'} end
            if redis.call('HGET', KEYS[2], field) ~= ARGV[2] then return {0, 'CONFLICT_CLAIMED'} end
            if ARGV[11] == '1' and redis.call('EXISTS', KEYS[6]) == 1 then return {0, 'CANCELLED'} end
            local raw = redis.call('HGET', KEYS[1], field)
            if not raw then return {0, 'MISSING'} end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or type(obj) ~= 'table' then return {0, 'BAD_PENDING'} end
            local status = obj['status']
            if status ~= 'APPROVED' and status ~= 'PENDING' and status ~= 'EXECUTED' then
              return {0, 'CONFLICT_STATUS'}
            end
            local index = redis.call('LLEN', KEYS[4])
            redis.call('RPUSH', KEYS[4], ARGV[6])
            redis.call('HSETNX', KEYS[5], ARGV[7], tostring(index) .. '|' .. ARGV[8])
            redis.call('HSET', KEYS[5], ARGV[9] .. tostring(index), ARGV[10])
            redis.call('HSET', KEYS[1], field, ARGV[3])
            for i = 1, 5 do redis.call('PEXPIRE', KEYS[i], ARGV[4]) end
            return {1, 'APPLIED'}
            """, List.class);

    /**
     * 台账落库 + 幂等索引<b>同一个原子步</b>。
     *
     * <p>为什么必须合成一条脚本：先 {@code RPUSH} 再 {@code HSET}，两步之间崩溃会留下
     * "台账有记录、索引没有"的洞 —— 下一次续跑按索引查会查不到，于是<b>再执行一遍</b>
     * （工具是导入/发布这类不可撤销的副作用）；反过来先写索引再推台账，则会留下
     * "索引指向一条不存在的记录"（读侧只能回落全表扫描，索引白建）。
     *
     * <p>索引下标在脚本内用 {@code LLEN} 现取（<b>推入前</b>的列表长度 = 本次记录的 0 基下标）：
     * Java 侧先读长度再推入会与并发写者竞争，拿到的下标指向别人的记录。
     *
     * <p>{@code HSETNX} 而非 {@code HSET}：同一条 {@code (runId, toolCallId)} 首次执行即建索引，
     * 之后的重放/重试不得改写"第一次是哪条记录"。
     *
     * <p><b>元数据投影</b>（C65）：同一条脚本再 {@code HSET} 一个保留字段
     * {@code ~meta:<index>}（{@code name/atMs/toolCallId}，无 {@code resultText}）—— 计数类读取只需
     * 这一份小投影，不必把整份台账（含大正文）拉过网络再逐条解析。投影与索引同键同寿，<b>不写索引
     * 的 field/value</b>，因此"台账有、索引没有"的索引不完整回落口径不受影响。
     *
     * @param KEYS[1] 台账 LIST 键 {@code ai:ledger:<runId>}
     * @param KEYS[2] 幂等索引 HASH 键 {@code ai:idem:<runId>}
     * @param ARGV[1] 台账记录 JSON
     * @param ARGV[2] 索引 field（{@code <runId>:<toolCallId>}）
     * @param ARGV[3] 索引 value 的后半段（{@code <outcome>|<code>|<executedBy>|<atMs>}；下标由脚本前插）
     * @param ARGV[4] TTL（毫秒，两个键同寿 = {@code app.ai.session-ttl}）
     * @param ARGV[5] 元数据投影 field 前缀（{@link #IDEM_META_FIELD_PREFIX}）
     * @param ARGV[6] 元数据投影 JSON（{@code {"name":...,"atMs":...,"toolCallId":...}}）
     */
    private static final RedisScript<Long> IDEM_PUSH_SCRIPT = new DefaultRedisScript<>("""
            -- IDEM_PUSH
            -- CLAIM_GATE: KEYS[3]=会话 claim 键, ARGV[7]=期望值（- = 不校验）
            if ARGV[7] ~= '-' and redis.call('GET', KEYS[3]) ~= ARGV[7] then
              return -1
            end
            local index = redis.call('LLEN', KEYS[1])
            redis.call('RPUSH', KEYS[1], ARGV[1])
            redis.call('HSETNX', KEYS[2], ARGV[2], tostring(index) .. '|' .. ARGV[3])
            redis.call('HSET', KEYS[2], ARGV[5] .. tostring(index), ARGV[6])
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            redis.call('PEXPIRE', KEYS[2], ARGV[4])
            return index
            """, Long.class);

    /**
     * 安全台账单键原子追加：{@code LPUSH + LTRIM + PEXPIRE} 在同一次脚本执行。
     *
     * <p>
     * 脚本只有一个键（{@code ai:safety:<tenantId>:<userId>:<sessionId>}），不引入跨槽问题。
     * 即使客户端丢失回包，只要脚本已经执行，列表写入、{@link #SAFETY_LEDGER_MAX} 条裁剪与会话 TTL
     * 就同时成立，不会留下没有 TTL 的新键。
     *
     * @param KEYS[1] 安全台账 LIST 键
     * @param ARGV[1] 事件 JSON
     * @param ARGV[2] 保留条数上限（{@link #SAFETY_LEDGER_MAX}）
     * @param ARGV[3] TTL（毫秒，{@code app.ai.session-ttl}）
     */
    private static final RedisScript<Long> APPEND_SAFETY_EVENT_SCRIPT = new DefaultRedisScript<>("""
            -- APPEND_SAFETY_EVENT
            redis.call('LPUSH', KEYS[1], ARGV[1])
            redis.call('LTRIM', KEYS[1], 0, tonumber(ARGV[2]) - 1)
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    /**
     * 业务活动锚点的<b>单键原子 max + 续期</b>（R1-09 / I-3）：{@code ai:activity:<runId>}。
     *
     * <p>
     * 为什么必须是 Lua：Java 侧 {@code GET → 比较 → SET} 在多实例并发时存在经典回拨窗口 ——
     * A（旧帧 1000）读到 0，B（新帧 2000）先 SET，A 再 SET 1000，锚点被旧帧回拨。读取侧虽然还会与
     * 事件日志尾部取 max 兜底，但尾部只探有限条；落后时钟的实例连续写旧帧时，最新帧会滑出探测窗。
     * 单键脚本在 Redis 的串行执行语义下"比较 + 写 + 续期"一次完成，既单调又只要 <b>1 次往返</b>
     * （流式热路径每个 delta 都走这里，2 次 RTT 会翻倍 emitLock 的持锁时间）。
     *
     * <p>
     * <b>坏值覆盖</b>（复审 M-4）：{@code tonumber} 失败按 0 处理，本次 {@code atMs} 正常写入 ——
     * 否则一个坏值会让该 run 的活动锚点失效到 TTL 到期。
     *
     * <p>
     * <b>时钟域</b>（复审 M-2）：{@code atMs} 是出帧节点的墙钟，判死用的是本节点 {@code now}。
     * 跨节点负偏会让活轮提前超龄，部署必须保证 NTP 同步；偏差应远小于 {@code zombie-margin}。
     *
     * @param KEYS[1] {@code ai:activity:<runId>}
     * @param ARGV[1] 帧的 {@code atMs}（毫秒）
     * @param ARGV[2] TTL（毫秒，{@code app.ai.session-ttl}）
     */
    private static final RedisScript<Long> ACTIVITY_TOUCH_SCRIPT = new DefaultRedisScript<>("""
            -- ACTIVITY_TOUCH
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            if not current then current = 0 end
            local incoming = tonumber(ARGV[1]) or 0
            if incoming > current then
              redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            else
              redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 1
            """, Long.class);

    /**
     * 业务序号<b>下界</b>的单键原子 max + 续期：{@code ai:seq:<runId>}（快照/序号同时丢失后的恢复批）。
     *
     * <p>为什么必须是 Lua：Java 侧 {@code GET → 比较 → SET} 会把并发发放的新号回拨（与本类活动锚点
     * 同一类窗口）。恢复只需保证"下一帧 &gt; 信封里的 seqFloor"，且<b>只升不降</b>：
     * 当前号已经更大 ⇒ 只续期、不改值。
     *
     * @param KEYS[1] {@code ai:seq:<runId>}
     * @param ARGV[1] 下界（信封的 {@code seqFloor}）
     * @param ARGV[2] TTL（毫秒，{@code app.ai.session-ttl}）
     */
    private static final RedisScript<Long> RAISE_SEQ_SCRIPT = new DefaultRedisScript<>("""
            -- RAISE_SEQ
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            if not current then current = 0 end
            local floor = tonumber(ARGV[1]) or 0
            if floor > current then
              redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
              return floor
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return current
            """, Long.class);

    /**
     * session→current 的<b>单键 compare-and-delete</b>（MI1）：{@code ai:session:current:<sessionId>}。
     *
     * <p>为什么必须是 Lua：Java 侧 {@code GET → 算回退 → DEL} 之间，同会话的新轮可能已经把
     * current 改成自己 —— 过期的 GET 会让终态轮把<b>别人的</b> current 删掉。单键脚本在 Redis 的
     * 串行执行语义下"读-比-删"一次完成：只有 current 仍等于本 runId 才删。
     *
     * <p><b>只碰 current 这一个键</b>：活跃 ZSET 不放进同一脚本（键不带同槽 tag，Cluster 下会
     * {@code CROSSSLOT}）；多实例强一致不在本修范围。
     *
     * @param KEYS[1] {@code ai:session:current:<sessionId>}
     * @param ARGV[1] 期望的 runId（本轮的 runId）
     * @return 1 = 已删；0 = current 已不是本 runId（不动作）
     */
    private static final RedisScript<Long> SESSION_CURRENT_CAS_DELETE_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_CURRENT_CAS_DELETE
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    /**
     * session→current 的<b>单键 compare-and-set</b>（MI1）：只有 current 仍等于本 runId 才回填
     * fallback，且 TTL 保持 {@code app.ai.session-ttl}（与会话/快照同寿）。
     *
     * <p>与 {@link #SESSION_CURRENT_CAS_DELETE_SCRIPT} 同因：{@code GET → 算回退 → SET} 的窗口里
     * current 可能已被新轮接管，无条件 SET 会把新轮的索引覆盖回旧轮。脚本同时承担 TTL 设置
     * （{@code SET ... PX}），不额外发一次 {@code EXPIRE}。
     *
     * @param KEYS[1] {@code ai:session:current:<sessionId>}
     * @param ARGV[1] 期望的 runId（本轮的 runId）
     * @param ARGV[2] fallback runId（回填值）
     * @param ARGV[3] TTL（毫秒，{@code app.ai.session-ttl}）
     * @return 1 = 已写；0 = current 已不是本 runId（不动作）
     */
    private static final RedisScript<Long> SESSION_CURRENT_CAS_SET_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_CURRENT_CAS_SET
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
              return 1
            end
            return 0
            """, Long.class);

    /**
     * session→current 的<b>单键 compare-and-PEXPIRE</b>（MI2）：值仍匹配才续期，不匹配不动作。
     *
     * <p>为什么必须是 Lua：确认门等待循环的续期是 {@code GET → 比较 → EXPIRE}，读到旧值之后
     * current 可能已被同会话的新轮接管 —— 无条件 {@code EXPIRE} 会把<b>新轮的</b> TTL 续掉
     * （索引寿命被旧轮的心跳拖着走）。脚本把比较与续期合成一个原子步。
     *
     * @param KEYS[1] {@code ai:session:current:<sessionId>}
     * @param ARGV[1] 期望的 runId（本轮的 runId）
     * @param ARGV[2] TTL（毫秒，{@code app.ai.session-ttl}）
     * @return 1 = 已续期；0 = 值不匹配/键不存在（不动作）
     */
    private static final RedisScript<Long> SESSION_CURRENT_CAS_PEXPIRE_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_CURRENT_CAS_PEXPIRE
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """, Long.class);

    /**
     * 会话→run 索引的<b>单键原子登记</b>：SADD 与 PEXPIRE 在同一个脚本步里完成。
     *
     * <p>为什么必须原子：session→runs 负责 purge 的终态轮发现，并与 session:active、gate/current
     * 共同构成候选面（无全局 {@code ai:runs} 回退）。
     * 拆成 {@code SADD → EXPIRE} 时，进程在两步之间死掉会留下<b>无 TTL 的索引</b>；
     * 反过来先 EXPIRE 后 SADD 则可能"TTL 已设、成员未落"。同一步写入让"有成员就有 TTL"始终成立。
     *
     * <p>只是单键脚本（{@code ai:session:runs:<sid>} 不带 hash tag）：Cluster 下仍落在
     * 同一个 slot，不需要 {@code CROSSSLOT} 处理。
     *
     * @param KEYS[1] {@code ai:session:runs:<sessionId>}
     * @param ARGV[1] runId
     * @param ARGV[2] TTL（毫秒，{@code app.ai.session-ttl}）
     * @return 1 = 已登记
     */
    private static final RedisScript<Long> SESSION_RUNS_REGISTER_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_RUNS_REGISTER
            redis.call('SADD', KEYS[1], ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return 1
            """, Long.class);

    /**
     * 只有 runId 仍是会话索引成员才续期，不 SADD，也不为无关 run 续期。
     */
    private static final RedisScript<Long> SESSION_RUNS_RENEW_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('SISMEMBER', KEYS[1], ARGV[1]) == 1 then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """, Long.class);

    /**
     * 轻量状态键的<b>值匹配删除</b>（取消写失败时的回滚）：只有现值仍等于本次写入的状态才删。
     *
     * <p>为什么不能直接 {@code DEL}：状态键与快照在同一时刻可能已被并发写者推进（例如本实例的
     * 取消写失败后，另一实例把轮次收尾成 {@code DONE} 并写了 {@code DONE}）——盲目删除会把
     * <b>并发 DONE 的状态</b>清掉，守卫随后回退解析快照，若快照读取失败就会放大成"不可知"。
     * 值匹配保证只回滚<b>自己写的那一份</b>。
     *
     * @param KEYS[1] {@code ai:runstate:<runId>} / {@code ARGV[1]} 期望值（本次写入的状态串）
     */
    private static final RedisScript<Long> RUN_STATE_CAS_DELETE_SCRIPT = new DefaultRedisScript<>("""
            -- RUN_STATE_CAS_DELETE
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    /**
     * 会话→活跃轮 ZSET 的<b>单键原子登记</b>：{@code ZADD} 与 {@code PEXPIRE} 同一个脚本步。
     *
     * <p>为什么必须原子：拆成 {@code ZADD → EXPIRE} 时，进程在两步之间死掉会留下<b>无 TTL 的活跃索引</b>
     * —— 它会永久参与"终态后回指"的候选排序（活轮/死轮混在一起，且键永不消失）。
     * 单键脚本（{@code ai:session:active:<sid>} 不带 hash tag）在 Cluster 下仍落同一 slot，
     * 不需要 {@code CROSSSLOT} 处理。
     *
     * @param KEYS[1] {@code ai:session:active:<sessionId>}
     * @param ARGV[1] runId / {@code ARGV[2]} score（毫秒）/ {@code ARGV[3]} TTL（毫秒）
     */
    private static final RedisScript<Long> SESSION_ACTIVE_TOUCH_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_ACTIVE_TOUCH
            redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    /**
     * <b>同槽批量续期</b>（RTT 收口）：一条 {@code EVAL} 续完整组键，替代逐键 {@code EXPIRE}。
     *
     * <p><b>为什么可以合批</b>：run 级续期面的键（含取消标志）都带同一个 hash tag
     * （{@code {c:<escaped-conversationId>}} ⇒ 同一槽），Cluster 下多键脚本合法；
     * 其它不带 tag 的读取键仍按槽分组单独续期，不与这些键混用。
     *
     * <p><b>逐键隔离</b>：脚本内每个键用 {@code redis.pcall} 包裹，单键失败（WRONGTYPE 等）只把该位标成
     * {@code -1}，其余键照常续期；返回数组与 KEYS 一一对应。连接类失败由 Java 侧沿 cause 链识别后
     * 立即收手，并把剩余键计为"未尝试"（I-3：不逐个等 {@code spring.data.redis.timeout}）。
     *
     * <p>脚本面不可用（替身/包装层不支持 {@code EVAL}、脚本被禁）时退回逐键 {@code EXPIRE}：
     * 语义完全不变，只多付 RTT —— 续期是养活性维护，不值得因为执行形态不同就整面放弃。
     *
     * <p><b>为什么返回字符串而不是数组</b>：模板是 {@code StringRedisTemplate}，脚本返回表/数组时
     * Spring 会按返回值类型（MULTI）<b>逐元素反序列化</b>，而 Lua 数字经 String 序列化器不是
     * {@code byte[]} ⇒ 运行期反序列化失败。用「逗号分隔的数字串」把每个键的结论带回来，走 String
     * 序列化器（与本模板的其余脚本同一条路径），格式简单且不依赖客户端类型的细节。
     *
     * @param KEYS 同一槽的键（顺序即返回串里各段顺序）
     * @param ARGV[1] TTL（毫秒）
     * @return 逗号分隔的每键结果（1 = 已续期；0 = 键不存在；-1 = 该键续期失败）
     */
    private static final RedisScript<String> RENEW_SAME_SLOT_SCRIPT = new DefaultRedisScript<>("""
            -- RENEW_SAME_SLOT
            local results = {}
            for i = 1, #KEYS do
              local res = redis.pcall('PEXPIRE', KEYS[i], ARGV[1])
              if type(res) == 'table' and res.err then
                results[i] = '-1'
              else
                results[i] = tostring(res)
              end
            end
            return table.concat(results, ',')
            """, String.class);

    /**
     * 认领结论；{@code CANCELLED} 与失败/他实例认领分开，供调用方走取消收尾。
     */
    public enum ClaimOutcome {

        /**
         * 本次由当前实例认领成功（可以执行）。
         */
        WON,

        /**
         * 已被他实例认领（不得执行，等它执行完）。
         */
        LOST,

        /**
         * fence 已推进到更高 epoch：本实例的续跑权已被接管（不得执行）。
         */
        STALE_FENCE,

        /**
         * 认领脚本已见取消事实：未写入新 claim，不得执行。
         */
        CANCELLED

    }

    /**
     * 认领结论。
     *
     * @param outcome 认领结论
     * @param epoch   本次认领试图使用的租约 epoch（0 = 无租约路径）
     * @param fence   认领时读到的 fence（0 = 无 fence 键/未持租未读）
     */
    public record ClaimResult(ClaimOutcome outcome, long epoch, long fence) {

        /**
         * 是否认领成功（{@link ClaimOutcome#WON}）。
         */
        @JsonIgnore
        public boolean isWon() {
            return this.outcome == ClaimOutcome.WON;
        }

    }

    @Autowired
    public RunStore(StringRedisTemplate redis, AiProperties properties, LeaseService leaseService) {
        this.redis = redis;
        this.properties = properties;
        this.leaseService = leaseService;
        this.instanceId = leaseService == null ? InstanceId.get() : leaseService.instanceId();
    }

    /**
     * 无租约设施的构造（单测/进程内替身）：语义不变。
     */
    public RunStore(StringRedisTemplate redis, AiProperties properties) {
        this(redis, properties, null);
    }

    public String instanceId() {
        return this.instanceId;
    }

    /**
     * run 级键族的 <b>hash tag</b>（B3c·R31）：{@code {c:<escaped-conversationId>}}。
     *
     * <h2>为什么同一轮的键必须同槽</h2>
     * 原生 Redis Cluster 下一条 {@code EVAL} 的 KEYS 必须落在同一槽，否则整条命令回
     * {@code CROSSSLOT}。本仓的多键脚本都压在"一轮的几个键"上（快照 + fence、台账 + 幂等索引、
     * 租约 + 取号 + fence）；{@link #deleteRun} 的多键 {@code DEL} 也随同一 tag 落回一个槽
     * （同槽 ⇒ 一条命令原子生效）。tag 只含会话槽，runId 放在 tag 之后；runId 自带会话
     * （{@link com.example.configmgr.ai.run.RunIds}），不再把租户/用户身份编码进键。
     *
     * <p><b>无会话 / 非法 runId</b>：拼键直接失败（不存在无归属 run 键）。
     */
    public static String runTag(String runId) {
        return RunKeyScope.tag(runId);
    }

    /**
     * run 级键名的<b>唯一拼接口</b>：{@code <prefix>{c:<cid>}:<runId>}。
     *
     * <p>所有"多键脚本/多键 DEL 会碰到"的 run 级键都从这里出（见 {@link #runTag(String)} 的清单）；
     * 只有单键命令使用的键才允许留在裸前缀上。
     */
    public static String runScopedKey(String prefix, String runId) {
        return RunKeyScope.scoped(prefix, runId);
    }

    public String runKey(String runId) {
        return runScopedKey(RUN_PREFIX, runId);
    }

    /**
     * 轻量状态键名（{@code ai:runstate:{c:<escaped-conversationId>}:<runId>}；与快照同 tag ⇒ 同槽）。
     *
     * <p>只装一个状态串，供判活/取消优先守卫读取：不必反序列化整份快照。读取一律走
     * {@link #runStatus(String)}（状态键缺失时回退快照），不要在别处直接 {@code GET}。
     */
    public String runStateKey(String runId) {
        return runScopedKey(RUN_STATE_PREFIX, runId);
    }

    /**
     * 一次状态写要落到轻量状态键上的值。
     *
     * <p>{@code cancelled=true} 时即使 {@code status} 不是 {@code CANCELLED} 也记 {@code CANCELLED}：
     * 守卫的判据是"status=CANCELLED <b>或</b> cancelled=true"，状态键必须保住同一口径，
     * 否则一条 {@code cancelled=true + status=RUNNING} 的中间态会让后续写把取消翻案。
     */
    private static String stateOf(RunSnapshot snapshot) {
        if (snapshot == null) {
            return "";
        }
        if (snapshot.isCancelled() || Objects.equals(RunSnapshot.CANCELLED, snapshot.getStatus())) {
            return RunSnapshot.CANCELLED;
        }
        String status = snapshot.getStatus();
        return StringUtils.defaultString(status);
    }

    public String pendingKey(String runId) {
        return runScopedKey(PENDING_PREFIX, runId);
    }

    public String claimKey(String runId) {
        return runScopedKey(CLAIM_PREFIX, runId);
    }

    public String ledgerKey(String runId) {
        return runScopedKey(LEDGER_PREFIX, runId);
    }

    /**
     * 幂等索引的 HASH 键名（{@code ai:idem:{c:<escaped-conversationId>}:<runId>}；与台账同槽）。
     */
    public String idemKey(String runId) {
        return runScopedKey(IDEM_PREFIX, runId);
    }

    /**
     * 幂等索引的 field：{@code <runId>:<toolCallId>}。
     *
     * <p>为什么把 runId 拼进 field：{@code toolCallId} 由上游模型生成，<b>只在单轮内唯一</b>；
     * 同一个 HASH 里若只按 toolCallId 记，续跑/重试时换了一轮却撞上同一个 id 就会误判"已执行"。
     */
    public static String idemField(String runId, String toolCallId) {
        return runId + ":" + StringUtils.defaultString(toolCallId);
    }

    /**
     * 已发放最大业务序号的键名（{@code ai:seq:{c:<escaped-conversationId>}:<runId>}；诊断/取证可直读）。
     */
    public String seqKey(String runId) {
        return runScopedKey(SEQ_PREFIX, runId);
    }

    /**
     * UI 恢复快照键名（{@code ai:uisnap:{c:<escaped-conversationId>}:<runId>}；与 {@code ai:run} 同槽同寿）。
     */
    public String uiSnapshotKey(String runId) {
        return runScopedKey(UI_SNAPSHOT_PREFIX, runId);
    }

    /**
     * UI 快照版本键名（{@code ai:uiver:{c:<escaped-conversationId>}:<runId>}；与快照同槽同寿）。
     */
    public String uiSnapshotVersionKey(String runId) {
        return runScopedKey(UI_SNAPSHOT_VERSION_PREFIX, runId);
    }

    /**
     * 终态 outbox 键名（{@code ai:termout:{c:<escaped-conversationId>}:<runId>}；与 {@code ai:run} 同槽同寿）。
     */
    public String terminalOutboxKey(String runId) {
        return runScopedKey(TERMINAL_OUTBOX_PREFIX, runId);
    }

    /**
     * 读取 UI 恢复快照原文。
     *
     * <p><b>缺失与不可用必须可区分</b>：键不存在返回 {@code null}；Redis 读失败<b>直接抛出</b>，
     * 不得伪装成"空快照"（那会让读方把不可恢复当成可恢复）。API 层如何映射失败由后续批次决定。
     */
    public String readUiSnapshot(String runId) {
        if (this.redis == null || runId == null) {
            return null;
        }
        return this.redis.opsForValue().get(uiSnapshotKey(runId));
    }

    /**
     * 读取 UI 快照版本（缺失返回 {@code null}）。
     *
     * <p>存在但不是十进制长整型 ⇒ 键已损坏：抛 {@link AiStateUnavailableException}（失败关闭），
     * 不得静默返回 {@code null} 把"损坏"伪装成"没有"。
     */
    public Long readUiSnapshotVersion(String runId) {
        if (this.redis == null || runId == null) {
            return null;
        }
        String value = this.redis.opsForValue().get(uiSnapshotVersionKey(runId));
        if (StringUtils.isBlank(value)) {
            return null;
        }
        try {
            return JsonValues.longValue(value);
        } catch (IllegalArgumentException ex) {
            throw new AiStateUnavailableException("UI snapshot version key is corrupted", ex);
        }
    }

    /**
     * 删除一轮的 UI 快照与版本（同槽，一条 {@code DEL}）。
     *
     * <p>常规轮次回收走 {@link #deleteRun}（与其余 run 键同一条原子 DEL）；本方法供只清理快照的
     * 显式入口使用。
     */
    public void deleteUiSnapshot(String runId) {
        if (this.redis == null || runId == null) {
            return;
        }
        this.redis.delete(List.of(uiSnapshotKey(runId), uiSnapshotVersionKey(runId)));
    }

    /**
     * 终态 outbox 的持久形态（HASH 字段原样读出）。
     *
     * @param payload  outbox 载荷（缺失为 null）
     * @param state    {@link TerminalOutbox#PENDING} / {@link TerminalOutbox#HISTORY_WRITTEN}
     * @param runEpoch 提交时的租约 epoch
     */
    public record TerminalOutboxState(TerminalOutbox payload, String state, long runEpoch) {

        public boolean historyWritten() {
            return Objects.equals(TerminalOutbox.HISTORY_WRITTEN, this.state);
        }

    }

    /**
     * 读取终态 outbox；缺失返回 {@code null}，HASH 损坏/不可解析抛 {@link AiStateUnavailableException}
     * （不得把"损坏"伪装成"没有"）。
     */
    public TerminalOutboxState readTerminalOutbox(String runId) {
        if (this.redis == null || runId == null) {
            return null;
        }
        String key = terminalOutboxKey(runId);
        Map<Object, Object> raw;
        try {
            raw = this.redis.opsForHash().entries(key);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to read terminal outbox " + runId, ex);
        }
        if (MapUtils.isEmpty(raw)) {
            return null;
        }
        Object payload = raw.get("payload");
        if (payload == null) {
            throw new AiStateUnavailableException("Terminal outbox payload is missing runId=" + runId);
        }
        String state = Objects.toString(raw.get("state"), TerminalOutbox.PENDING);
        long epoch = 0L;
        try {
            epoch = Long.parseLong(Objects.toString(raw.get("runEpoch"), "0"));
        } catch (NumberFormatException ex) {
            throw new AiStateUnavailableException("Terminal outbox runEpoch is corrupted runId=" + runId, ex);
        }
        return new TerminalOutboxState(TerminalOutbox.fromJson(payload.toString()), state, epoch);
    }

    /**
     * relay 的 {@code HISTORY_WRITTEN} 推进（幂等）。outbox 已不存在返回 {@code false}：
     * 说明另一 relay 已完成或记录已过期，调用方不得据此声称本次写入成功。
     */
    public boolean markTerminalOutboxHistoryWritten(String runId) {
        if (this.redis == null || runId == null) {
            return false;
        }
        Long result = this.redis.execute(TERMINAL_OUTBOX_MARK_WRITTEN_SCRIPT, List.of(terminalOutboxKey(runId)),
                String.valueOf(ttlFor(runId).toMillis()));
        return result != null && result > 0L;
    }

    /**
     * 删除终态 outbox：仅当记录仍是本 run 的该 epoch（旧 relay 不得删除新提交）。
     *
     * @return true = 已删除或本就不存在；false = epoch 不符（未删除）
     */
    public boolean deleteTerminalOutbox(String runId, long runEpoch) {
        if (this.redis == null || runId == null) {
            return false;
        }
        Long result = this.redis.execute(TERMINAL_OUTBOX_DELETE_SCRIPT, List.of(terminalOutboxKey(runId)),
                String.valueOf(runEpoch));
        return result != null && result > 0L;
    }

    /**
     * 终态提交前把 outbox 纳入全局恢复索引；全局索引失败/容量满必须阻断提交（失败关闭），
     * 身份窄索引由 {@link #markRecoveryDue} 尽力登记。
     */
    private void markTerminalOutboxDue(RunSnapshot snapshot) {
        long tenantId = snapshot.getTenantId();
        long userId = snapshot.getUserId();
        if (!TenantKeyScope.hasIdentity(tenantId, userId)) {
            return;
        }
        markRecoveryDue(tenantId, userId, snapshot.getRunId(), Math.max(0L, snapshot.getUpdatedAtMs()));
    }

    /**
     * 终态原子提交：{@code ai:run}/{@code ai:runstate}/{@code ai:uisnap}/{@code ai:uiver}/{@code ai:termout}
     * 由一次 run 槽 Lua 同成同败。取消优先与首个终态获胜在同一脚本内裁决。
     *
     * <p><b>不清理 session:current</b>：清理属于 relay 的 {@code HISTORY_WRITTEN} 之后一步，
     * 由 {@link TerminalOutboxRelay} 负责；本方法只写终态事实与 outbox。
     */
    public TerminalCommitResult commitTerminal(RunSnapshot snapshot, String uiSnapshotJson, long snapshotVersion,
                                               String outboxJson) {
        if (snapshot == null || StringUtils.isBlank(uiSnapshotJson) || StringUtils.isBlank(outboxJson)) {
            throw new IllegalArgumentException("terminal commit requires snapshot, ui snapshot and outbox");
        }
        try (RunIdentityScope.Scope ignored = openSnapshotWriteScope(snapshot)) {
            String runId = snapshot.getRunId();
            LeaseService.LeaseAuthority authority = runLeaseAuthority(runId);
            if (authority.isReadOnly()) {
                warnReadOnly(runId, authority, "terminal commit");
                return TerminalCommitResult.READ_ONLY;
            }
            long epoch = heldRunEpoch(runId);
            if (epoch > 0L) {
                snapshot.setRunEpoch(epoch);
            }
            snapshot.setUpdatedAtMs(System.currentTimeMillis());
            Duration ttl = ttlFor(runId);
            // 先登记发现面再提交：即使提交成功后进程崩溃，恢复发现面仍能看到待 relay 的轮次。
            markTerminalOutboxDue(snapshot);
            Long result = executeTerminalCommit(snapshot, uiSnapshotJson, snapshotVersion, outboxJson, epoch, ttl, false);
            if (result < 0L) {
                return TerminalCommitResult.STALE_EPOCH;
            }
            if (result == 0L) {
                String current = runStatus(runId);
                return Objects.equals(RunSnapshot.CANCELLED, current)
                        && !Objects.equals(RunSnapshot.CANCELLED, stateOf(snapshot))
                        ? TerminalCommitResult.CANCELLED_PRIORITY : TerminalCommitResult.ALREADY_TERMINAL;
            }
            afterTerminalCommit(snapshot, ttl);
            return TerminalCommitResult.COMMITTED;
        }
    }

    /**
     * <b>CANCELLED 同终态缺 done 的窄修复</b>：仅当 runstate 与请求都仍是 CANCELLED、且没有同/异终态
     * outbox 冲突时，复用终态提交脚本的同一次 run 槽原子能力补写 UI 投影与 outbox；不写
     * {@code ai:run}/{@code ai:runstate}/lease/fence。
     *
     * <p>repairMode 的判据顺序与普通提交一致：<b>fence → current → outbox</b>。匹配 outbox 也不能绕过
     * DONE/FAILED/非终态或 stale fence。仅 CLAIMED/RESUMED 后读存储 outbox；读失败返回 UNAVAILABLE，
     * 调用方不得发帧（RESUMED 必须以存储 payload 为准）。
     */
    public TerminalRepair commitCancelledTerminalRepair(RunSnapshot snapshot, String uiSnapshotJson,
                                                        long snapshotVersion, String outboxJson) {
        if (snapshot == null || !Objects.equals(RunSnapshot.CANCELLED, snapshot.getStatus())) {
            return new TerminalRepair(TerminalRepairResult.STATE_MISMATCH, null);
        }
        if (StringUtils.isBlank(uiSnapshotJson) || StringUtils.isBlank(outboxJson)) {
            return new TerminalRepair(TerminalRepairResult.UNAVAILABLE, null);
        }
        try (RunIdentityScope.Scope ignored = openSnapshotWriteScope(snapshot)) {
            return repairCancelledTerminalInScope(snapshot, uiSnapshotJson, snapshotVersion, outboxJson);
        }
    }

    private TerminalRepair repairCancelledTerminalInScope(RunSnapshot snapshot, String uiSnapshotJson,
                                                          long snapshotVersion, String outboxJson) {
        String runId = snapshot.getRunId();
        LeaseService.LeaseAuthority authority = runLeaseAuthority(runId);
        if (authority.isReadOnly()) {
            warnReadOnly(runId, authority, "cancelled terminal repair");
            return new TerminalRepair(TerminalRepairResult.READ_ONLY, null);
        }
        long epoch = heldRunEpoch(runId);
        if (epoch > 0L) {
            snapshot.setRunEpoch(epoch);
        }
        snapshot.setUpdatedAtMs(System.currentTimeMillis());
        Duration ttl = ttlFor(runId);
        // 与普通提交同序：先登记发现面，再执行脚本；拒写/冲突留下的 ABSENT due 由恢复发现面观察。
        markTerminalOutboxDue(snapshot);
        Long result;
        try {
            result = executeTerminalCommit(snapshot, uiSnapshotJson, snapshotVersion, outboxJson, epoch, ttl, true);
        } catch (RuntimeException ex) {
            log.warn("cancelled terminal repair script failed runId={} (kept for retry)", runId, ex);
            return new TerminalRepair(TerminalRepairResult.UNAVAILABLE, null);
        }
        TerminalRepairResult mapped = switch (result.intValue()) {
            case 1 -> TerminalRepairResult.CLAIMED;
            case 2 -> TerminalRepairResult.RESUMED;
            case 4 -> TerminalRepairResult.OUTBOX_CONFLICT;
            case -1 -> TerminalRepairResult.STALE_EPOCH;
            default -> TerminalRepairResult.STATE_MISMATCH;
        };
        if (mapped != TerminalRepairResult.CLAIMED && mapped != TerminalRepairResult.RESUMED) {
            return new TerminalRepair(mapped, null);
        }
        TerminalOutboxState stored;
        try {
            stored = readTerminalOutbox(runId);
        } catch (RuntimeException ex) {
            log.warn("cancelled terminal repair outbox reread failed runId={} (no frame from this attempt)", runId, ex);
            return new TerminalRepair(TerminalRepairResult.UNAVAILABLE, null);
        }
        if (stored == null) {
            log.warn("cancelled terminal repair outbox missing after claim runId={} (no frame from this attempt)", runId);
            return new TerminalRepair(TerminalRepairResult.UNAVAILABLE, null);
        }
        return new TerminalRepair(mapped, stored);
    }

    private Long executeTerminalCommit(RunSnapshot snapshot, String uiSnapshotJson, long snapshotVersion,
                                       String outboxJson, long epoch, Duration ttl, boolean repairMode) {
        String runId = snapshot.getRunId();
        String json;
        try {
            json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize run snapshot " + runId, ex);
        }
        List<String> keys = List.of(runKey(runId), runStateKey(runId), uiSnapshotKey(runId),
                uiSnapshotVersionKey(runId), terminalOutboxKey(runId), fenceKey(runId));
        Object[] args = {json, stateOf(snapshot), String.valueOf(ttl.toMillis()), uiSnapshotJson,
                String.valueOf(snapshotVersion), outboxJson, String.valueOf(epoch), repairMode ? "1" : "0"};
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Long result = this.redis.execute(TERMINAL_COMMIT_OUTBOX_SCRIPT, keys, args);
                if (result == null) {
                    throw new AiStateUnavailableException("Terminal commit script returned no result runId=" + runId);
                }
                return result;
            } catch (RuntimeException ex) {
                if (!isConnectionFailure(ex) || attempt >= 2) {
                    throw new AiStateUnavailableException("Failed to commit terminal state " + runId, ex);
                }
                sleepTerminalRetry(attempt);
            }
        }
        throw new AiStateUnavailableException("Failed to commit terminal state " + runId);
    }

    private static void sleepTerminalRetry(int attempt) {
        try {
            Thread.sleep(25L * (attempt + 1));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void afterTerminalCommit(RunSnapshot snapshot, Duration ttl) {
        String runId = snapshot.getRunId();
        releaseRunLease(runId);
        forgetRunIndexRepair(snapshot.getTenantId(), snapshot.getUserId(), runId);
        if (StringUtils.isNotBlank(snapshot.getSessionId())) {
            registerSessionRunIndexBestEffort(snapshot.getSessionId(), snapshot.getTenantId(),
                    snapshot.getUserId(), runId, ttl);
        }
    }

    /**
     * 请求帧已发位的 HASH 键名（{@code ai:req:{c:<escaped-conversationId>}:<runId>}）。
     */
    public String reqKey(String runId) {
        return runScopedKey(REQ_PREFIX, runId);
    }

    /**
     * 决策 guard / WAL 的 HASH 键名（{@code ai:decided:{c:<escaped-conversationId>}:<runId>}）。
     */
    public String decidedKey(String runId) {
        return runScopedKey(DECIDED_PREFIX, runId);
    }

    /**
     * 续跑权租约键名（{@code ai:lease:run:{c:<escaped-conversationId>}:<runId>}；{@code RecoveryCoordinator} 接线用同一个入口）。
     *
     * <p>租约只进<b>单键</b>脚本（ACQUIRE/RENEW/VERIFY/RELEASE），本不需要同槽；带 tag 是因为它属于
     * {@link #deleteRun} 的"一轮 16 键"—— 同 tag 才能把轮次回收收成<b>一条</b>原子的 {@code DEL}。
     * 键形里含 runId 之外的字符，反解必须走 {@link #runIdFromLeaseKey(String)}（只认会话槽当前键形），
     * 不要在别处 {@code substring} 猜。
     */
    public String runLeaseKey(String runId) {
        return runScopedKey(LEASE_RUN_PREFIX, runId);
    }

    /**
     * 本轮<b>取号计数器</b>键名：{@code ai:lease:epoch:{c:<escaped-conversationId>}:<runId>}（与租约键同槽）。
     *
     * <p>为什么需要它：fencing 比较的是"这一轮的 epoch 与这一轮的 fence"，
     * 只有<b>与租约键同槽</b>的计数器才能被塞进抢租脚本的同一个原子步里；号与占用一旦分开，
     * 迟到者就可能拿到比已落库 fence 更小的号，之后每次写回都被 {@code STALE_EPOCH} 拒 ——
     * fail-closed 变成永久卡死。
     *
     * <p>与 {@link LeaseService#EPOCH_PREFIX} 是同一个键（LeaseService 按租约键的 hash tag 推导），
     * 本方法只是给"按 runId 取键"的调用方（deleteRun / 续期 / 运维面）一个入口；
     * 两者一致由 {@code ClusterSlotTest} 直接断言，避免各拼一份。
     *
     * <h2>取号与 fence 的对账</h2>
     * 抢租脚本是<b>三键</b>的（租约 / 计数器 / fence）：取号时会与 fence 对账，号 ≤ fence 就抬到
     * {@code fence+1}。计数器为空或落后于 fence 时，下一次 acquire 会当场抬到合法号，
     * 因此不存在需要外部预置"全局 epoch"的初始化步骤。
     */
    public String runLeaseEpochKey(String runId) {
        return runScopedKey(LeaseService.EPOCH_PREFIX, runId);
    }

    /**
     * 从续跑租约键反解 runId（{@code ConfirmGate#runIdOf} 的唯一取用口）。
     *
     * <p>只认当前键形 {@code ai:lease:run:{c:<escaped-cid>}:<runId>}
     * （{@link RunKeyScope#parseScopedKey}）：无 tag、旧身份 tag、tag 与 runId 不一致的键一律返回
     * {@code null} —— 判据退化比猜一个 runId 安全（不会把未识别的键误判成别人的轮次）。
     *
     * <p><b>身份口径</b>：本方法只回答 runId（身份一律由 runId 对应的会话记录提供）。
     * 需要会话槽的路径走 {@link #runRefFromLeaseKey(String)} —— 不匹配的键在那里同样返回 {@code null}。
     *
     * @return runId；键不匹配/为空返回 {@code null}（调用方按"没有可靠判据"处理）
     */
    public static String runIdFromLeaseKey(String key) {
        RunKeyScope.RunRef ref = runRefFromLeaseKey(key);
        return ref == null ? null : ref.runId();
    }

    /**
     * 从续跑租约键反解<b>会话槽 + runId</b>（系统恢复/跨实例接管按记录恢复身份的唯一入口）。
     *
     * @return 会话槽归属；无 tag、旧身份 tag、tag 与 runId 不一致的键返回 {@code null}
     * —— 无归属键不得被猜成任何会话
     */
    public static RunKeyScope.RunRef runRefFromLeaseKey(String key) {
        return key == null ? null : RunKeyScope.parseScopedKey(LEASE_RUN_PREFIX, key);
    }

    /**
     * fence 键名（{@code ai:fence:run:{c:<escaped-conversationId>}:<runId>}；与快照同槽 = FENCED_SET 的前提）。
     */
    public String fenceKey(String runId) {
        return runScopedKey(FENCE_RUN_PREFIX, runId);
    }

    // ── 轮次快照 ────────────────────────────────────────────────────────────

    /**
     * 建立一轮的外置快照：<b>身份、模型身份、生效参数与请求原文必须在同一笔里完整冻结</b>。
     *
     * <p>为什么冻结在"创建"这一笔：同一 run 的续跑可能落在几分钟甚至几天之后，此间用户可能改了
     * 全局默认温度/默认模型。续跑重算会让同一轮前后半段跑在不同参数上，而历史与 {@code done.model}
     * 都说"同一轮"。因此生效值（含 null）随第一笔快照固化，续跑只读不改。
     *
     * <p>请求原文同样并进这一笔：终态补写用户条目只认快照里的 {@code requestText}，而快照历史
     * 会被 {@code prompt.getInstructions()}（请求侧未标记的 user 副本）多次重写 —— 原文单独存一份
     * 才不会被覆盖。字段随首笔 {@code persist} 落库，不需要建快照之后再来一次整对象 save。
     *
     * <h2>失败语义</h2>
     * 首笔快照是这一轮<b>唯一的持久面</b>：写不进去就没有重挂、没有续跑、没有取消终态可落。
     * 本方法用<b>原子 create-if-absent</b> 写首笔快照，失败即失败：
     * <ul>
     * <li>runId 非法，或 runId 自带的会话与 sessionId 不一致 ⇒ {@link IllegalArgumentException}；</li>
     * <li>快照已存在（并发创建者/他身份记录）⇒ {@link IllegalStateException}，<b>绝不覆盖</b>；</li>
     * <li>Redis 写异常（序列化/连接/脚本失败）⇒ {@link AiStateUnavailableException}；</li>
     * <li>只有 created=true 才补写 session→run / {@code ai:runs} 索引；created=false 不得用调用方快照盲补索引。</li>
     * </ul>
     *
     * <p>{@code create} 与 {@link #createWithRequestExtraBody} 都用于<b>新建</b>快照：冻结请求扩展
     * 并写 presence=true（null/空 Map 同样 present=true）。{@code requestExtraBodyPresent} 是当前协议的
     * 必需字段，读取侧缺它即按非法数据处理（不得退回"继承当前扩展"）。</p>
     *
     * @param providerId      库内 provider id；{@code null} = env 合成行（种子尚未落库/无 DB 行）
     * @param modelId         本轮使用的模型名（请求体 {@code model} 的原值）
     * @param frozen          生效参数（必须非 null；字段可为 null = 当时没有值）
     * @param clientRequestId 前端在 /chat 发送前生成、并存于本页签镜像的请求 id
     * @param requestText     本轮用户请求原文（必须非空白）
     * @param turnStartedAtMs 本轮请求起点（epoch ms，&gt; 0）
     * @throws AiStateUnavailableException 首笔快照未落库（Redis 写失败）
     * @throws IllegalStateException       快照已存在（原子条件创建未写入，绝不覆盖）
     * @throws IllegalArgumentException    runId/sessionId 不一致、缺身份/请求原文/请求起点，或未冻结参数
     */
    public RunSnapshot create(String runId, String sessionId, AiContext context, List<Message> history,
                              MessageJsonCodec codec, Long providerId, String modelId, RunSnapshot.FrozenParams frozen,
                              String clientRequestId, String requestText, long turnStartedAtMs) {
        return createWithRequestExtraBody(runId, sessionId, context, history, codec, providerId, modelId, frozen, null,
                clientRequestId, requestText, turnStartedAtMs);
    }

    public RunSnapshot createWithRequestExtraBody(String runId, String sessionId, AiContext context, List<Message> history,
                                                  MessageJsonCodec codec, Long providerId, String modelId, RunSnapshot.FrozenParams frozen,
                                                  Map<String, Object> requestExtraBody, String clientRequestId, String requestText,
                                                  long turnStartedAtMs) {
        return createWithReasoningPolicy(runId, sessionId, context, history, codec, providerId, modelId, frozen,
                requestExtraBody, clientRequestId, requestText, turnStartedAtMs, null, false);
    }

    public RunSnapshot createWithReasoningPolicy(String runId, String sessionId, AiContext context, List<Message> history,
                                                 MessageJsonCodec codec, Long providerId, String modelId, RunSnapshot.FrozenParams frozen,
                                                 Map<String, Object> requestExtraBody, String clientRequestId, String requestText, long turnStartedAtMs,
                                                 String reasoningEffort, boolean reasoningReplayEnabled) {
        return createWithTurnId(null, runId, sessionId, context, history, codec, providerId, modelId, frozen,
                requestExtraBody, clientRequestId, requestText, turnStartedAtMs, reasoningEffort, reasoningReplayEnabled);
    }

    /**
     * 新建一轮并<b>显式指定 turnId</b>（B3d-b）：新 run 复用原 turn 时传入原 turnId；
     * {@code null} = 为这一轮生成独立 turnId。
     *
     * <p>runId 与 turnId 是两个身份：前者是 Redis 键/租约/快照，后者是 B1 事实归组。
     */
    public RunSnapshot createWithTurnId(String turnId, String runId, String sessionId, AiContext context,
                                        List<Message> history, MessageJsonCodec codec, Long providerId, String modelId,
                                        RunSnapshot.FrozenParams frozen, Map<String, Object> requestExtraBody,
                                        String clientRequestId, String requestText, long turnStartedAtMs,
                                        String reasoningEffort, boolean reasoningReplayEnabled) {
        validateInitialSnapshot(runId, modelId, requestText, turnStartedAtMs, frozen);
        String conversationId = RunIds.conversationIdOf(runId);
        if (!Objects.equals(conversationId, sessionId)) {
            throw new IllegalArgumentException("runId conversation must equal sessionId runId=" + runId
                    + " conversationId=" + conversationId + " sessionId=" + sessionId);
        }
        TenantUser identity = RequestContextUtils.require();
        RunSnapshot snapshot = newInitialSnapshot(turnId, runId, sessionId, context, history, codec, providerId,
                modelId, frozen, requestExtraBody, clientRequestId, requestText, turnStartedAtMs, identity);
        snapshot.freezeReasoningPolicies(reasoningEffort, reasoningReplayEnabled);
        if (!isCreatedIfAbsent(snapshot)) {
            throw new IllegalStateException("Run snapshot already exists or was not created; refusing to overwrite runId="
                    + runId);
        }
        return snapshot;
    }

    /**
     * 新建一轮并显式指定 turnId（默认冻结参数/无请求扩展）。
     */
    public RunSnapshot createWithTurnId(String turnId, String runId, String sessionId, AiContext context,
                                        List<Message> history, MessageJsonCodec codec, Long providerId, String modelId,
                                        RunSnapshot.FrozenParams frozen, String clientRequestId, String requestText,
                                        long turnStartedAtMs) {
        return createWithTurnId(turnId, runId, sessionId, context, history, codec, providerId, modelId, frozen,
                null, clientRequestId, requestText, turnStartedAtMs, null, false);
    }

    private static void validateInitialSnapshot(String runId, String modelId, String requestText, long turnStartedAtMs,
                                                RunSnapshot.FrozenParams frozen) {
        if (frozen == null) {
            throw new IllegalArgumentException("Initial snapshot must freeze effective parameters runId=" + runId);
        }
        if (StringUtils.isBlank(modelId)) {
            throw new IllegalArgumentException("Initial snapshot must freeze the model name runId=" + runId);
        }
        if (StringUtils.isBlank(requestText)) {
            throw new IllegalArgumentException("Initial snapshot must record the original request runId=" + runId);
        }
        if (turnStartedAtMs <= 0L) {
            throw new IllegalArgumentException("Initial snapshot must record the request start runId=" + runId);
        }
    }

    private RunSnapshot newInitialSnapshot(String turnId, String runId, String sessionId, AiContext context,
                                           List<Message> history, MessageJsonCodec codec, Long providerId, String modelId,
                                           RunSnapshot.FrozenParams frozen, Map<String, Object> requestExtraBody,
                                           String clientRequestId, String requestText, long turnStartedAtMs,
                                           TenantUser identity) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setTurnId(StringUtils.defaultIfBlank(turnId, UUID.randomUUID().toString()));
        snapshot.setSessionId(sessionId);
        snapshot.setClientRequestId(clientRequestId);
        snapshot.setRequestText(requestText);
        snapshot.setTurnStartedAtMs(turnStartedAtMs);
        snapshot.setTenantId(identity.tenantId());
        snapshot.setUserId(identity.userId());
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(CorrectionPrefixes.withoutRunInternalState(context).toMap());
        snapshot.setProviderId(providerId);
        snapshot.setModelId(modelId);
        snapshot.freezeParams(frozen);
        snapshot.freezeRequestExtraBody(requestExtraBody);
        snapshot.setCreatedBy(this.instanceId);
        snapshot.setCreatedAtMs(System.currentTimeMillis());
        return snapshot;
    }

    /**
     * 写入轮次快照（唯一写口）。
     *
     * <h2>写权限（续租 fencing 收口批）</h2>
     * 先问 {@link #runLeaseAuthority(String)}：
     * <ul>
     * <li>{@code HELD} ⇒ 走 Lua fence 写（{@code ai:fence:run:<runId>} 记"已落库的最大 epoch"，
     *     本次 epoch 必须 {@code ≥ fence} 才允许落库，并在同一步把 fence 推到本次 epoch）。
     *     陈旧 epoch（换主后的旧主人）因此写不进去 —— 拒绝只记 {@code STALE_EPOCH} 日志、不抛异常；</li>
     * <li>{@code LOST} / {@code UNAVAILABLE} ⇒ <b>只读</b>：这一笔不落库、不释放租约、不动 session
     *     索引，只留一条 WARN。<b>这才是"丢租后 A 的终态不得覆盖 B 的 DONE"的落点</b> ——
     *     把 {@code heldRunEpoch == 0} 当"无租约 ⇒ plain SET"时，丢租后视图正好是 0；</li>
     * <li>{@code NEVER_HELD} ⇒ 保留红线 E3 的 plain {@code SET}（无租约设施 / 首轮 / 单实例降级），
     *     TTL 仍是 {@code app.ai.session-ttl}。"从未持租"必须与"持过但已丢"区分开，且只有前者
     *     才允许普通写。</li>
     * </ul>
     *
     * <p>写终态时 best-effort 释放本实例持有的续跑租约（{@link #releaseRunLease}）—— 正常收尾的轮
     * 不该让下一个实例等 TTL。
     *
     * <h2>取消优先状态 CAS（状态键优先）</h2>
     * <b>所有非取消状态</b>（{@code RUNNING} / {@code SUSPENDED} / {@code DONE} / {@code FAILED}）的写
     * 都走一次状态 CAS：Lua 在<b>同一个原子步</b>里先读轻量状态键 {@code ai:runstate:<runId>}
     * （与快照<b>同 hash tag ⇒ 同槽</b>），读到 {@code CANCELLED} ⇒ <b>拒写并直接返回</b>（不覆盖取消终态，
     * 也不执行后面的会话索引 / 租约副作用）；<b>状态键缺失</b>时才回退 {@code cjson} 解析<b>当前</b>快照
     * （判 {@code status=CANCELLED} 或 {@code cancelled=true}，快照口径不变），两者都不可读则按
     * "可用性优先"照常写。持租分支用 {@link #FENCED_TERMINAL_SET_SCRIPT}
     * （fence 比较在同一脚本内），无租约分支用
     * {@link #TERMINAL_SET_IF_NOT_CANCELLED_SCRIPT}；两条脚本都在<b>同一步里把快照与状态键一起写入</b>
     * （同 TTL），状态键因此不会与快照分叉，并随快照<b>同生同死</b>（{@link #deleteRun} 一并删）。
     * fence 语义不变；{@code CANCELLED} 自己的写不受限（幂等重写取消态照常落库）。
     *
     * <p><b>为什么 RUNNING / SUSPENDED 也在守卫内</b>：续跑入口都是先检查取消、
     * 再把快照写成 RUNNING —— 检查与写之间取消可能恰好落库；只守终态时，这条
     * CANCELLED → RUNNING 的翻案会把用户已停止的轮重新驱动起来（比 FAILED 翻案更危险：
     * 前端会重挂到一条不该再跑的轮上）。<b>不变量：任何状态写入都不得从 CANCELLED 转出。</b>
     *
     * <p><b>为什么 FAILED 也要同一守卫</b>：失败出口三条（{@code fail()} /
     * {@code emptyReply()} / {@code AiController} 的环外异常 catch）都写 FAILED，而 FAILED 与 DONE
     * 一样是<b>不可逆终态</b>；"取消先到 ⇒ 失败不得翻案"与"成功不得翻案"是同一条口径。
     * 三条出口共用 {@link #saveTerminalUnlessCancelled(RunSnapshot)}，本方法因此也享受同一判据
     * （不因为调用方用 {@code save} 还是可判定变体而分叉）。
     *
     * <p><b>边界</b>：这是"快照状态不得从取消态进其它状态"的原子守卫，<b>不是</b>分布式事务 ——
     * 记忆窗口的整窗写回不在这一个原子步内（见 {@code ResilientChatService#finishSuccess} 的落库后复读）。
     */
    public void save(RunSnapshot snapshot) {
        isPersist(snapshot);
    }

    /**
     * 组合写门快照写：run lease + 会话 claim 同时校验；claim 丢失/不可用/被接管时返回 false 且不落库。
     */
    public boolean save(RunSnapshot snapshot, ClaimToken claim) {
        return isPersist(snapshot, claim);
    }

    /**
     * <b>仅当该轮快照尚不存在时创建</b>（恢复路径的条件写口；<b>绝不覆盖活快照</b>）。
     *
     * <h2>为什么需要它</h2>
     * 恢复的形态是"读到不存在 ⇒ 用执行信封重建一份"。读与写之间若有并发创建者（另一实例刚恢复，
     * 或这一轮刚被别处重建），无条件 {@link #save} 会把那份更新的运行事实覆盖掉 ——
     * {@code messageJson} 被清空、{@code round}/{@code toolSteps} 回拨到信封时的旧值。
     * 本方法把"存在性判定 + 写"放进<b>同一个原子步</b>（{@link #CREATE_IF_ABSENT_SCRIPT} /
     * {@link #FENCED_CREATE_IF_ABSENT_SCRIPT}）：已存在 ⇒ 不写并返回 {@code false}，
     * 由调用方改读并发那一份（不得用信封快照覆盖）。
     *
     * <h2>与 {@link #save} 同一套守卫</h2>
     * 键由 runId 的会话槽拼（{@code {c:<escaped-conversationId>}:<runId>}）；写作用域由<b>记录身份</b>约束
     * （{@link #openSnapshotWriteScope}：错身份直接拒写，无记录身份同样拒写 —— 没有无身份命名空间）。
     * 续跑权只读（LOST/UNAVAILABLE）、持租时 fence 陈旧、快照已存在 ⇒ 都不写。
     * 只有 created=true 才走 {@link #afterSnapshotWrite} 与索引补写；created=false 不得用调用方快照盲补索引。
     *
     * @return {@code true} = 本次创建并落库；{@code false} = 已有快照（不覆盖）或无写权限
     */
    public boolean isCreatedIfAbsent(RunSnapshot snapshot) {
        try (RunIdentityScope.Scope ignored = openSnapshotWriteScope(snapshot)) {
            return isCreateIfAbsentInScope(snapshot);
        }
    }

    public boolean createIfAbsent(RunSnapshot snapshot) {
        return isCreatedIfAbsent(snapshot);
    }

    private static String snapshotJson(RunSnapshot snapshot) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize run snapshot " + snapshot.getRunId(), ex);
        }
    }

    private boolean isCreateIfAbsentInScope(RunSnapshot snapshot) {
        snapshot.setUpdatedAtMs(System.currentTimeMillis());
        String runId = snapshot.getRunId();
        LeaseService.LeaseAuthority authority = runLeaseAuthority(runId);
        if (authority.isReadOnly()) {
            warnReadOnly(runId, authority, "run snapshot (conditional create)");
            return false;
        }
        // B3d：首轮创建快照同样走组合写门 —— 执行上下文已在驱动入口注册，claim 丢失/被接管时不得建档。
        ClaimToken effectiveClaim = resolveClaimToken(runId, null);
        if (effectiveClaim != null
                && !isClaimWritePermitted(runId, effectiveClaim, "run snapshot (conditional create)")) {
            return false;
        }
        if (!RunSnapshot.isTerminal(snapshot.getStatus())
                && TenantKeyScope.hasIdentity(snapshot.getTenantId(), snapshot.getUserId())
                && readRunSnapshotRaw(runId) == null) {
            markRecoveryDue(snapshot.getTenantId(), snapshot.getUserId(), runId,
                    recoveryDueAt(snapshot.getUpdatedAtMs()));
        }
        long epoch = heldRunEpoch(runId);
        if (epoch > 0L) {
            snapshot.setRunEpoch(epoch);
        }
        String json = snapshotJson(snapshot);
        Duration ttl = ttlFor(runId);
        String state = stateOf(snapshot);
        // 条件创建同样预留创建节点的节流位：afterSnapshotWrite 的 RUNNING 节流拍据此跳过，
        // 由下面的创建节点补写统一执行（避免同一笔写两次）。
        primeRunIndexRepair(snapshot, runId);
        Long created = executeCreateIfAbsent(runId, json, ttl, state, epoch, effectiveClaim);
        if (created == null) {
            // 生产脚本恒回 0/1；null 只可能来自"脚本没被执行"（替身未建模）。条件语义此时不可判定 ⇒
            // 按未创建处理：调用方改读并发那一份，读不到就失败关闭（绝不退回无条件写）。
            log.warn("conditional snapshot create returned no script result runId={} "
                    + "(treating as not created; caller reads existing snapshot)", runId);
            return false;
        }
        if (created <= 0L) {
            // 已有快照（并发创建者/已恢复过）：本方法没有写入，也<b>不得</b>用调用方快照盲补索引
            // （调用方可能是另一身份；索引必须来自实际记录并校验 owner）。先行登记的 member 不回滚：
            // 该 score 不证明本次调用拥有该 run，删除会误删并发成功者的有效发现面；多余 member 由其他
            // 写入更新，或由 Sweeper 按权威快照安全 defer/清理。
            return false;
        }
        afterSnapshotWrite(snapshot, runId);
        // 恢复路径同样要出现在 restart 的发现面里：挂起/终态已由 afterSnapshotWrite 直接补过，
        // 这里只补它没覆盖的状态（RUNNING 的节流拍已被 prime 跳过，避免同一笔写两次 SADD）。
        if (!isRepairRunIndexStatus(snapshot)) {
            addRunIndexBestEffort(snapshot, runId);
        }
        return true;
    }

    private Long executeCreateIfAbsent(String runId, String json, Duration ttl, String state, long epoch,
                                       ClaimToken effectiveClaim) {
        try {
            return epoch > 0L
                    ? this.redis.execute(FENCED_CREATE_IF_ABSENT_SCRIPT,
                    List.of(runKey(runId), fenceKey(runId), runStateKey(runId), claimKeyForRun(runId)), json,
                    String.valueOf(epoch), String.valueOf(ttl.toMillis()), state, claimExpected(effectiveClaim))
                    : this.redis.execute(CREATE_IF_ABSENT_SCRIPT,
                    List.of(runKey(runId), runStateKey(runId), claimKeyForRun(runId)), json,
                    String.valueOf(ttl.toMillis()), state, claimExpected(effectiveClaim));
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to write run snapshot " + runId, ex);
        }
    }

    /**
     * 取消优先终态写的<b>可判定变体</b>：与 {@link #save} <b>同一条写路径、同一个
     * 原子判据</b>，只是把"这一笔到底有没有落库"如实返回给调用方。
     *
     * <p>谁需要它：{@code fail()} / {@code emptyReply()} / {@code AiController} 的环外异常出口 ——
     * 被守卫拒写（当前快照已是取消态）时，它们<b>不得</b>再发自己的失败终帧（取消侧会发
     * {@code done{cancelled:true}}），否则一轮会出现两条终帧。
     *
     * @return {@code true} = 已落库（或本就无需守卫生效）；{@code false} = 这一笔被拒写
     * （当前快照是取消态，或本实例已无续跑权；也不改会话索引 / 租约）
     */
    public boolean saveTerminalUnlessCancelled(RunSnapshot snapshot) {
        return isStatusSavedUnlessCancelled(snapshot);
    }

    /**
     * <b>任意状态写入</b>的取消优先原子守卫（可判定变体）—— 与 {@link #save} 同一条写路径，
     * 但把"这一笔到底有没有落库"如实返回。
     *
     * <p>适用面 = <b>所有非取消状态</b>（RUNNING / SUSPENDED / DONE / FAILED）。它与
     * {@link #saveTerminalUnlessCancelled} 是同一个原子判据，区别只在名字与调用意图：
     * 终态出口用前者（语义是"终态不得翻案取消"），
     * <b>重跑/续跑的状态转换用本方法</b>（语义是"不得从 CANCELLED 转出"）。
     *
     * <p>为什么重跑不能直接用 {@link #save}：入口的取消复核与这笔记账之间
     * 没有原子性，而 {@code save} 的返回值是 void —— 即使守卫拒写，调用方也无从知道，仍会继续
     * 交棒线程池驱动这一轮。本方法把拒写变成可分支的事实：{@code false} ⇒ 取消已先到，
     * 调用方必须返回取消语义、<b>不得</b>再驱动。
     *
     * @return {@code true} = 已落库；{@code false} = 这一笔被拒写（当前快照是取消态，<b>或</b>
     * 本实例已无续跑权 / fence 已推进到更高 epoch）。调用方必须复核后再决定取消语义
     * 还是续跑权语义，不能一律当成"已取消"。
     */
    public boolean isStatusSavedUnlessCancelled(RunSnapshot snapshot) {
        return isPersist(snapshot);
    }

    /**
     * 挂起期 context 的原子条件写（{@code /confirm}、{@code /frontend-tool-result} 与确认门失败回写共用）。
     *
     * <p>只替换 {@code context}，不重写调用方持有的整份快照：先读取当前快照并校验仍为
     * {@code SUSPENDED}、{@code runEpoch}/{@code updatedAtMs} 与调用方读取值一致；请求字段由
     * 当前版本构造（其他字段原样保留），再以原始 JSON 的 SHA-1 做条件写。脚本在 Redis 内再次校验
     * 状态、代次、时间戳与原始版本；任一不一致即返回 false，不落库。
     *
     * <p>成功时刷新快照/状态键 TTL，并调用一次 {@link #afterSnapshotWrite} 保持现有索引联动；
     * 失败只返回 false；Redis 读写失败按 {@link AiStateUnavailableException} 失败关闭。
     *
     * @param snapshot 调用方读取到的快照（期望值来源；本方法不修改它）
     * @param context  要写入的完整 context；空 Map 表示清空 context
     * @return true = 已按读取版本写入；false = 快照已推进、已非挂起或原始版本变化，未写
     */
    public boolean isContextUpdatedIfSuspended(RunSnapshot snapshot, Map<String, Object> context) {
        if (snapshot == null || context == null) {
            return false;
        }
        long expectedEpoch = snapshot.getRunEpoch();
        long expectedUpdatedAtMs = snapshot.getUpdatedAtMs();
        try (RunIdentityScope.Scope ignored = openSnapshotWriteScope(snapshot)) {
            String runId = snapshot.getRunId();
            String raw = readRunSnapshotRaw(runId);
            if (raw == null) {
                return false;
            }
            ObjectNode stored = suspendedSnapshotAtVersion(raw, runId, expectedEpoch, expectedUpdatedAtMs);
            if (stored == null) {
                return false;
            }
            String json = contextUpdatedJson(stored, context, runId);
            if (!isContextCasWritten(runId, json, raw, expectedEpoch, expectedUpdatedAtMs)) {
                return false;
            }
            afterSnapshotWrite(snapshot, runId);
            return true;
        }
    }

    private String readRunSnapshotRaw(String runId) {
        try {
            return this.redis.opsForValue().get(runKey(runId));
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to read run snapshot for context CAS " + runId, ex);
        }
    }

    private ObjectNode suspendedSnapshotAtVersion(String raw, String runId, long expectedEpoch, long expectedUpdatedAtMs) {
        JsonNode stored;
        try {
            stored = AiJsonUtils.OBJECT_MAPPER.readTree(raw);
        } catch (Exception ex) {
            log.warn("suspended context CAS skipped: snapshot unreadable runId={}", runId, ex);
            return null;
        }
        if (stored == null || !stored.isObject()
                || !Objects.equals(RunSnapshot.SUSPENDED, stored.path("status").asText(null))
                || exactSnapshotLong(stored, "runEpoch") != expectedEpoch
                || exactSnapshotLong(stored, "updatedAtMs") != expectedUpdatedAtMs) {
            return null;
        }
        return (ObjectNode) stored;
    }

    private String contextUpdatedJson(ObjectNode stored, Map<String, Object> context, String runId) {
        if (MapUtils.isEmpty(context)) {
            stored.remove("context");
        } else {
            stored.set("context", AiJsonUtils.OBJECT_MAPPER.valueToTree(context));
        }
        stored.put("contextPresent", true);
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(stored);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize run snapshot " + runId, ex);
        }
    }

    private boolean isContextCasWritten(String runId, String json, String raw, long expectedEpoch,
                                        long expectedUpdatedAtMs) {
        Long written;
        try {
            written = this.redis.execute(CONTEXT_SET_IF_SUSPENDED_SCRIPT,
                    List.of(runKey(runId), runStateKey(runId)),
                    json, String.valueOf(expectedEpoch), String.valueOf(expectedUpdatedAtMs),
                    String.valueOf(ttlFor(runId).toMillis()), sha1Hex(raw));
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to write suspended context " + runId, ex);
        }
        return written != null && written > 0L;
    }

    private static long exactSnapshotLong(JsonNode snapshot, String field) {
        JsonNode value = snapshot.get(field);
        if (value == null || value.isNull()) {
            return Long.MIN_VALUE;
        }
        if (value.isTextual()) {
            return NumberUtils.toLong(value.textValue(), Long.MIN_VALUE);
        }
        return value.isIntegralNumber() ? value.longValue() : Long.MIN_VALUE;
    }

    private static String sha1Hex(String raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1")
                    .digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-1 is unavailable", ex);
        }
    }

    /**
     * 快照写入的<b>身份作用域</b>：键以<b>记录归属</b>为准（续跑/恢复/跨实例接管都发生在原请求之后，
     * 身份唯一来源是这条记录），而不是"当前线程碰巧是谁"。
     *
     * <ul>
     * <li>记录有身份 ⇒ 在记录身份下写入；当前上下文是另一个身份 ⇒ <b>直接拒绝</b>
     *     （否则一笔记错身份的写会落到别人的同名 runId 上）；</li>
     * <li>记录<b>没有</b>身份（0/0/不可用）⇒ <b>拒绝</b>：写侧不得 adopt 成任何身份，
     *     也不存在无身份命名空间可写；</li>
     * <li>当前上下文是另一个身份 ⇒ <b>拒绝</b>（见上）。</li>
     * </ul>
     */
    private RunIdentityScope.Scope openSnapshotWriteScope(RunSnapshot snapshot) {
        TenantUser owner = recordIdentityOf(snapshot);
        TenantUser current = RequestContextUtils.currentOrNull();
        if (owner == null) {
            throw new IllegalStateException("Refusing to write run snapshot without ownership (0/0) runId=" + snapshot.getRunId()
                    + " (currentIdentity=" + current + "): missing record identity fails closed; no anonymous namespace exists");
        }
        if (current != null && !Objects.equals(owner, current)) {
            throw new IllegalStateException("Refusing to write a run snapshot owned by another identity runId=" + snapshot.getRunId() + " (recordOwner="
                    + owner + ", currentIdentity=" + current + "): run keys include identity in their hash tag; writing with the wrong identity could overwrite another owner's run");
        }
        return RunIdentityScope.open(owner);
    }

    private boolean isPersist(RunSnapshot snapshot) {
        return isPersist(snapshot, null);
    }

    private boolean isPersist(RunSnapshot snapshot, ClaimToken claim) {
        try (RunIdentityScope.Scope ignored = openSnapshotWriteScope(snapshot)) {
            return isPersistInScope(snapshot, claim);
        }
    }

    private boolean isPersistInScope(RunSnapshot snapshot) {
        return isPersistInScope(snapshot, null);
    }

    private boolean isPersistInScope(RunSnapshot snapshot, ClaimToken claim) {
        snapshot.setUpdatedAtMs(System.currentTimeMillis());
        String runId = snapshot.getRunId();
        // 续租 fencing 收口批：写权限由 authority 判定，不再用 epoch==0 当"可写"。
        // LOST（确定丢租）/ UNAVAILABLE（设施异常，无法确认）⇒ 只读：这一笔不落库。
        LeaseService.LeaseAuthority authority = runLeaseAuthority(runId);
        if (authority.isReadOnly()) {
            warnReadOnly(runId, authority, "run snapshot");
            return false;
        }
        // B3d：执行链必须同时持有会话 claim（显式 claim 或已注册执行上下文）；丢失/不可用/被接管一律拒写。
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (effectiveClaim != null && !isClaimWritePermitted(runId, effectiveClaim, "run snapshot")) {
            return false;
        }
        if (Objects.equals(RunSnapshot.SUSPENDED, snapshot.getStatus())
                && TenantKeyScope.hasIdentity(snapshot.getTenantId(), snapshot.getUserId())) {
            markRecoveryDue(snapshot.getTenantId(), snapshot.getUserId(), runId,
                    recoveryDueAt(snapshot.getUpdatedAtMs()));
        }
        long epoch = heldRunEpoch(runId);
        if (epoch > 0L) {
            snapshot.setRunEpoch(epoch);
        }
        String json;
        try {
            json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize run snapshot " + runId, ex);
        }
        // 取消优先状态守卫的适用面：所有非取消状态（RUNNING / SUSPENDED / DONE / FAILED）。
        // CANCELLED 自己不受限（幂等重写取消态照常落库）；不变量 = 任何状态写入不得从 CANCELLED 转出。
        boolean guardedStatus = isGuardedStatus(snapshot.getStatus());
        String state = stateOf(snapshot);
        if (epoch > 0L) {
            // 持租：fenced 脚本已在同一步落快照 + fence + 状态键（取消态由脚本自身拒写），
            // 成功即完成本次写入 —— 不得再执行无 fence 的 plain 重写，否则旧视图会覆盖接管者的新 JSON。
            if (!persistFenced(runId, snapshot, guardedStatus, json, epoch, state, effectiveClaim)) {
                return false;
            }
        } else {
            // 无租约（NEVER_HELD）：保留 plain 写与取消守卫；lease-less 观测只属于这一支。
            if (!isPlainPersisted(runId, snapshot, guardedStatus, json, state, effectiveClaim)) {
                return false;
            }
        }
        // T2b-D#1：快照持久化成功后联动 session → current 轮索引（全部走本方法这一唯一通道，
        // 不会漏分支）。批G · G1：**RUNNING 也写** —— 纯文本轮从不 SUSPENDED，若只按 SUSPENDED
        // 建索引，`/runs/current` 对该轮恒 `found:false`，刷新后前端没有任何"这一轮还在跑"的可发现面
        // （否则整条回答静默消失）。终态照旧清除（取消后不留索引）。
        // 终态分支统一走判定函数（不散点比对字面量）。
        afterSnapshotWrite(snapshot, runId);
        return true;
    }

    private boolean isPlainPersisted(String runId, RunSnapshot snapshot, boolean guardedStatus, String json,
                                     String state, ClaimToken effectiveClaim) {
        warnIfFenceIsAhead(runId);
        try {
            if (guardedStatus) {
                if (!isTerminalSetIfNotCancelled(runId, json, state, effectiveClaim)) {
                    log.warn("{} refused snapshot write runId={} (snapshot already "
                            + "cancelled: not overwriting CANCELLED, no index/lease change)", snapshot.getStatus(), runId);
                    return false;
                }
            } else {
                // CANCELLED 自己的写：先落轻量状态键、再落快照。
                // 顺序刻意是"状态键在前"：若快照写失败而状态键已写，残留的是 CANCELLED ——
                // 守卫会继续拒绝所有非取消写（安全方向）；反过来（快照 CANCELLED、状态键还是旧
                // 的非取消值）会让后续写把取消翻案。快照失败时回滚状态键，异常照旧上抛。
                writeCancelStateThenSnapshot(runId, json, state);
            }
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to write run snapshot " + runId, ex);
        }
        return true;
    }

    private boolean persistFenced(String runId, RunSnapshot snapshot, boolean guardedStatus, String json, long epoch,
                                  String state, ClaimToken claim) {
        boolean written = guardedStatus ? isFencedTerminalSet(runId, json, epoch, state, claim)
                : isFencedSet(runId, json, epoch, state, claim);
        if (written) {
            return true;
        }
        if (guardedStatus) {
            Long fence = fenceAheadOf(runId, epoch);
            if (fence != null) {
                log.warn("STALE_EPOCH refused snapshot write runId={} status={} epoch={} fence={} "
                                + "(fence advanced to a higher epoch: another instance took over this run)", runId, snapshot.getStatus(),
                        epoch, fence);
            } else {
                log.warn("{} refused snapshot write runId={} epoch={} (stale fence or snapshot "
                        + "already cancelled: not overwriting CANCELLED, no index/lease change)", snapshot.getStatus(), runId, epoch);
            }
        } else {
            log.warn("STALE_EPOCH refused snapshot write runId={} epoch={} (fence "
                    + "advanced to a higher epoch: another instance took over this run)", runId, epoch);
        }
        return false;
    }

    /**
     * 快照写成功后的<b>唯一联动段</b>（{@link #persistInScope} 与 {@link #createIfAbsentInScope} 共用）：
     * session → current 轮索引、会话→run 索引原子登记/续期；终态清 current 索引并释放续跑租约。
     *
     * <p>刻意抽出来而不是两处各写一遍：这些联动是"快照落库后该发生什么"的单一事实源。
     * 会话→run 索引<b>幂等补写</b>：首轮漏写、{@code createIfAbsent} 恢复出来的轮、后续任意一次 save
     * 都能自愈（best-effort：快照已经落库，索引失败不能反过来让写快照失败）。
     *
     * <p><b>全局 {@code ai:runs} 的补写口径</b>（性能专项 + 自愈）：{@code SUSPENDED} 与终态属低频
     * 状态写，这里直接补；{@code RUNNING} 不在每次 save 时写，而是走
     * {@link #repairRunIndexThrottled} 的<b>每 run 60s 至多一次</b>节流自愈 —— 覆盖"创建节点补写
     * 失败、轮次却一直 RUNNING 直到崩溃"的缺口，同时不退回热路径写。创建类节点
     * （{@link #create} / {@link #createIfAbsent}）另有自己的补写入口。
     */
    private void afterSnapshotWrite(RunSnapshot snapshot, String runId) {
        String status = snapshot.getStatus();
        if (Objects.equals(RunSnapshot.SUSPENDED, status) || Objects.equals(RunSnapshot.RUNNING, status)) {
            markSessionCurrent(snapshot.getSessionId(), runId);
        } else if (RunSnapshot.isTerminal(status)) {
            clearSessionCurrent(snapshot.getSessionId(), runId);
            releaseRunLease(runId);
            // 进程内节流状态必须随终态清理（否则表里留着已收尾的轮，等于慢性增长）。
            forgetRunIndexRepair(snapshot.getTenantId(), snapshot.getUserId(), runId);
        }
        String sessionId = snapshot.getSessionId();
        if (StringUtils.isNotBlank(sessionId)) {
            // session→runs 负责 purge 的终态轮发现，与 session:active、gate/current 共同构成候选面；
            // 这里用同一原子脚本补登记 + 续期，覆盖"首轮 SADD 漏写 / createIfAbsent 恢复 / 后续 save"三种自愈入口。
            registerSessionRunIndexBestEffort(sessionId, snapshot.getTenantId(), snapshot.getUserId(), runId,
                    ttlFor(runId));
        }
        if (isRepairRunIndexStatus(snapshot)) {
            // 低频状态写（挂起 / 终态）顺手补恢复发现面：失败只 WARN，下一次低频写或创建节点会再补。
            addRunIndexBestEffort(snapshot, runId);
        } else {
            // RUNNING 的热路径：按 run 节流（默认 60s）补一次，覆盖"create 的 SADD 失败后一直 RUNNING
            // 直到崩溃"的自愈缺口，同时不退回"每次 save 都 SADD"。
            repairRunIndexThrottled(snapshot, runId);
        }
    }

    /**
     * 为<b>创建节点</b>预留节流位（创建类入口在写快照之前调用）。
     *
     * <p>目的：创建节点自己做一次补写，同时让 {@link #afterSnapshotWrite} 的 RUNNING 节流拍在同一笔
     * 写里跳过 —— 既不丢"创建补写"，也不会同一笔快照写触发两次 {@code SADD}。
     * 创建补写失败后，第一次重试在 {@value #RUN_INDEX_REPAIR_INTERVAL_MS}ms 之后（有界节流）。
     */
    private void primeRunIndexRepair(RunSnapshot snapshot, String runId) {
        if (snapshot == null || runId == null) {
            return;
        }
        long tenantId = snapshot.getTenantId();
        long userId = snapshot.getUserId();
        if (!TenantKeyScope.hasIdentity(tenantId, userId)) {
            return;
        }
        String member = RunKeyScope.indexMember(tenantId, userId, runId);
        if (CollectionUtils.size(this.runIndexRepairAtMs) >= RUN_INDEX_REPAIR_CAP && !this.runIndexRepairAtMs.containsKey(member)) {
            this.runIndexRepairAtMs.clear();
        }
        this.runIndexRepairAtMs.put(member, System.currentTimeMillis());
    }

    /**
     * {@code ai:runs} 的<b>节流自愈</b>：同一 run 至多每 {@value #RUN_INDEX_REPAIR_INTERVAL_MS}ms
     * 尝试补写一次（{@link #addRunIndexBestEffort} 自身已 best-effort，失败不抛）。
     *
     * <p>只对<b>有记录身份</b>的轮次记账（没有记录身份的轮次拼不出索引成员，也不进恢复发现面）。
     * 表有界：终态/删除会移除条目，超过 {@value #RUN_INDEX_REPAIR_CAP} 条时整体清空。
     */
    private void repairRunIndexThrottled(RunSnapshot snapshot, String runId) {
        if (snapshot == null || runId == null) {
            return;
        }
        long tenantId = snapshot.getTenantId();
        long userId = snapshot.getUserId();
        if (!TenantKeyScope.hasIdentity(tenantId, userId)) {
            return;
        }
        String member = RunKeyScope.indexMember(tenantId, userId, runId);
        long now = System.currentTimeMillis();
        Long last = this.runIndexRepairAtMs.get(member);
        if (last != null && now - last < RUN_INDEX_REPAIR_INTERVAL_MS) {
            return;
        }
        if (CollectionUtils.size(this.runIndexRepairAtMs) >= RUN_INDEX_REPAIR_CAP && !this.runIndexRepairAtMs.containsKey(member)) {
            // 有界：整体清空（清空只影响"下一次补写提前"，不影响正确性）。
            this.runIndexRepairAtMs.clear();
        }
        this.runIndexRepairAtMs.put(member, now);
        addRunIndexBestEffort(snapshot, runId);
    }

    /**
     * 清理节流自愈的进程内状态（终态写 / 删除轮次必须调用）。
     *
     * <p>身份不可用（{@code 0/0}）时无事可做：这类轮次从未进入节流表。
     */
    private void forgetRunIndexRepair(long tenantId, long userId, String runId) {
        if (runId == null || !TenantKeyScope.hasIdentity(tenantId, userId)) {
            return;
        }
        this.runIndexRepairAtMs.remove(RunKeyScope.indexMember(tenantId, userId, runId));
    }

    /**
     * 该状态写是否属于"低频、可顺手补 {@code ai:runs}"的节点。
     *
     * <p>挂起态（{@code SUSPENDED}）与终态都是一轮里至多几次的写；{@code RUNNING} 是每帧/每拍都
     * 可能发生的热路径，必须排除，否则等于退回"每次 save 都 SADD"。
     */
    private static boolean isRepairRunIndexStatus(RunSnapshot snapshot) {
        String status = snapshot.getStatus();
        return Objects.equals(RunSnapshot.SUSPENDED, status) || RunSnapshot.isTerminal(status);
    }

    /**
     * {@code CANCELLED} 的普通写（无租约、无守卫分支）：<b>先写轻量状态键、再写快照</b>。
     *
     * <p>为什么是"状态键在前"：守卫只信任状态键里的 {@code CANCELLED}（非取消值会继续解析快照）。
     * 若反序（快照先落地、状态键写失败），残留的旧状态串会让后续非取消写通过守卫 ——
     * 正是"取消被翻案"；而状态键先落、快照失败时残留的是 {@code CANCELLED}（守卫继续拒绝所有
     * 非取消写，安全方向），本方法随后按<b>值匹配</b>回滚状态键（不误删并发写者刚落下的 DONE）
     * 并把异常上抛。
     */
    private void writeCancelStateThenSnapshot(String runId, String json, String state) {
        Duration ttl = ttlFor(runId);
        this.redis.opsForValue().set(runStateKey(runId), state, ttl);
        try {
            this.redis.opsForValue().set(runKey(runId), json, ttl);
        } catch (RuntimeException ex) {
            // 值匹配回滚：只删"本次写的 CANCELLED"，不误删并发写者刚落下的 DONE/其它状态。
            rollbackCancelState(runId, state);
            throw ex;
        }
    }

    /**
     * 回滚取消写留下状态键（值匹配；脚本不可用时宁可不删 —— 残留 CANCELLED 是安全方向）。
     */
    private void rollbackCancelState(String runId, String expectedState) {
        try {
            this.redis.execute(RUN_STATE_CAS_DELETE_SCRIPT, List.of(runStateKey(runId)), expectedState);
        } catch (RuntimeException rollbackEx) {
            log.warn("lightweight state key rollback failed runId={} (leftover "
                    + "CANCELLED only rejects non-cancel writes more strictly)", runId, rollbackEx);
        }
    }

    /**
     * 会话→run 索引的原子登记/续期（best-effort；快照已落库，失败留给后续 save 自愈）。
     */
    private void registerSessionRunIndexBestEffort(String sessionId, long tenantId, long userId, String runId,
                                                   Duration ttl) {
        try {
            this.redis.execute(SESSION_RUNS_REGISTER_SCRIPT, List.of(sessionRunsKey(sessionId, tenantId, userId)),
                    runId, String.valueOf(ttl.toMillis()));
        } catch (Exception ex) {
            log.warn("session->run index backfill failed sessionId={} runId={} (snapshot stored; later writes self-heal)",
                    sessionId, runId, ex);
        }
    }

    /**
     * 快照写后的索引物化：身份列表随真实快照写登记；恢复索引只登记非终态 due 候选。
     * 每个 ZSET 都在单键 Lua 内同时 ZADD + PEXPIRE；终态只摘出恢复索引，不为其续期。
     */
    private void addRunIndexBestEffort(RunSnapshot snapshot, String runId) {
        long tenantId = snapshot.getTenantId();
        long userId = snapshot.getUserId();
        if (!TenantKeyScope.hasIdentity(tenantId, userId)) {
            return;
        }
        String member = RunKeyScope.indexMember(tenantId, userId, runId);
        try {
            String listKey = runListIndexKey(tenantId, userId);
            String identityDueKey = identityRecoveryDueKey(tenantId, userId);
            String ttlMs = String.valueOf(ttlFor(runId).toMillis());
            this.redis.execute(ZSET_INDEX_REGISTER_SCRIPT, List.of(listKey),
                    String.valueOf(Math.max(0L, snapshot.getUpdatedAtMs())), runId, ttlMs);
            if (RunSnapshot.isTerminal(snapshot.getStatus())) {
                if (readTerminalOutbox(runId) == null) {
                    this.redis.opsForZSet().remove(RECOVERY_DUE_INDEX, member);
                    this.redis.opsForZSet().remove(identityDueKey, runId);
                }
            } else {
                markRecoveryDue(tenantId, userId, runId, recoveryDueAt(snapshot.getUpdatedAtMs()));
            }
        } catch (Exception ex) {
            log.warn("run recovery/list index backfill failed runId={} (later writes self-heal)", runId, ex);
        }
    }

    private long recoveryDueAt(long activeAtMs) {
        return Math.max(0L, activeAtMs) + this.properties.getResume().getZombieAge().toMillis();
    }

    private static String runListIndexKey(long tenantId, long userId) {
        return RUN_LIST_INDEX_PREFIX + tenantId + ":" + userId;
    }

    private static String identityRecoveryDueKey(long tenantId, long userId) {
        return RECOVERY_DUE_IDENTITY_PREFIX + tenantId + ":" + userId;
    }

    /**
     * 恢复索引先行登记：单键 Lua 完成容量检查、ZADD 与 TTL 只增；全局索引失败/容量满直接失败关闭。
     * 身份窄索引只作请求侧派生发现面，写失败仅 WARN（全局索引才是后台恢复权威）。
     */
    public void markRecoveryDue(long tenantId, long userId, String runId, long dueAtMs) {
        if (!TenantKeyScope.hasIdentity(tenantId, userId) || StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("Recovery due requires valid identity and runId");
        }
        String member = RunKeyScope.indexMember(tenantId, userId, runId);
        String due = String.valueOf(Math.max(0L, dueAtMs));
        String ttlMs = String.valueOf(ttlFor(runId).toMillis());
        try {
            Long result = this.redis.execute(RECOVERY_MARK_DUE_SCRIPT, List.of(RECOVERY_DUE_INDEX),
                    member, due, ttlMs, String.valueOf(RECOVERY_DUE_CAPACITY));
            if (result == null || result <= 0L) {
                throw new AiStateUnavailableException("Recovery due index rejected runId=" + runId
                        + " result=" + result);
            }
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to mark recovery due runId=" + runId, ex);
        }
        try {
            Long identity = this.redis.execute(RECOVERY_MARK_DUE_SCRIPT,
                    List.of(identityRecoveryDueKey(tenantId, userId)), runId, due, ttlMs,
                    String.valueOf(RECOVERY_DUE_CAPACITY));
            if (identity == null || identity <= 0L) {
                log.warn("identity recovery due write rejected runId={} result={}", runId, identity);
            }
        } catch (RuntimeException ex) {
            log.warn("identity recovery due write failed runId={}", runId, ex);
        }
    }

    /**
     * 当前写者的 pending/decision/前端结果/TIMEOUT 写前索引先行：索引失败/容量满直接失败关闭。
     */
    private void markRecoveryDueForStateWrite(String runId) {
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null || !TenantKeyScope.hasIdentity(identity.tenantId(), identity.userId())) {
            throw new AiStateUnavailableException("Cannot mark recovery due without owner identity runId=" + runId);
        }
        markRecoveryDue(identity.tenantId(), identity.userId(), runId, System.currentTimeMillis());
    }

    /**
     * 后台 defer：score-CAS + 严格前移 + ZADD XX；不复活、不回退、不写 TTL。
     */
    public boolean isRecoveryCandidateDeferred(RecoveryCandidate candidate, long nextDueAtMs) {
        if (candidate == null || StringUtils.isBlank(candidate.rawMember())
                || nextDueAtMs <= candidate.dueAtMs()) {
            return false;
        }
        try {
            Long result = this.redis.execute(RECOVERY_DEFER_SCRIPT, List.of(RECOVERY_DUE_INDEX),
                    String.valueOf(candidate.dueAtMs()), String.valueOf(nextDueAtMs), candidate.rawMember());
            return result != null && result > 0L;
        } catch (RuntimeException ex) {
            log.warn("recovery candidate defer failed member={}", candidate.rawMember(), ex);
            return false;
        }
    }

    /**
     * score-CAS 清理：只允许 TERMINAL_SETTLED 调用；score 已变化或 member 已删返回 false，
     * 不复活、不延寿。
     */
    public boolean isRecoveryCandidateRemoved(RecoveryCandidate candidate) {
        if (candidate == null || StringUtils.isBlank(candidate.rawMember())) {
            return false;
        }
        try {
            Long removed = this.redis.execute(RECOVERY_REMOVE_SCRIPT, List.of(RECOVERY_DUE_INDEX),
                    String.valueOf(candidate.dueAtMs()), candidate.rawMember());
            if (removed == null || removed <= 0L) {
                return false;
            }
            if (candidate.ref() != null) {
                try {
                    this.redis.execute(RECOVERY_REMOVE_SCRIPT,
                            List.of(identityRecoveryDueKey(candidate.ref().tenantId(), candidate.ref().userId())),
                            String.valueOf(candidate.dueAtMs()), candidate.ref().runId());
                } catch (RuntimeException ex) {
                    log.warn("identity recovery candidate cleanup failed runId={}", candidate.ref().runId(), ex);
                }
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("recovery candidate cleanup failed member={}", candidate.rawMember(), ex);
            return false;
        }
    }

    /**
     * 恢复扫描的 lease 复核时刻：无 lease 返回 now；有效 PTTL 返回 now+PTTL；
     * 无 TTL 或读取异常失败关闭，不伪造活跃。
     */
    public long runLeaseReviewAtMs(String runId, long nowMs) {
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("runId is required");
        }
        Long pttl;
        try {
            pttl = this.redis.getExpire(runLeaseKey(runId), TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to read run lease PTTL runId=" + runId, ex);
        }
        if (pttl == null) {
            throw new AiStateUnavailableException("Run lease PTTL returned no result runId=" + runId);
        }
        if (pttl == -2L) {
            return nowMs;
        }
        if (pttl < 0L) {
            throw new AiStateUnavailableException("Run lease has no TTL runId=" + runId);
        }
        long review = nowMs + pttl;
        return review < nowMs ? Long.MAX_VALUE : review;
    }

    /**
     * 只有成员仍以本次读取的 score 存在才推迟；不写 TTL。
     */
    public boolean isRecoveryCandidateDeferred(String runId, long tenantId, long userId, long expectedDueAtMs,
                                               long nextDueAtMs) {
        try {
            String member = RunKeyScope.indexMember(tenantId, userId, runId);
            String ttlMs = String.valueOf(ttlFor(runId).toMillis());
            Long deferred = this.redis.execute(RECOVERY_DEFER_SCRIPT, List.of(RECOVERY_DUE_INDEX),
                    String.valueOf(expectedDueAtMs), String.valueOf(Math.max(0L, nextDueAtMs)), member, ttlMs);
            if (deferred == null || deferred <= 0L) {
                return false;
            }
            Long identityDeferred = this.redis.execute(RECOVERY_DEFER_SCRIPT,
                    List.of(identityRecoveryDueKey(tenantId, userId)), String.valueOf(expectedDueAtMs),
                    String.valueOf(Math.max(0L, nextDueAtMs)), runId, ttlMs);
            return identityDeferred != null && identityDeferred > 0L;
        } catch (Exception ex) {
            if (LogSampling.canAcquire("recovery-candidate-defer")) {
                log.warn("recovery candidate defer failed runId={}", runId, ex);
            }
            return false;
        }
    }

    /**
     * score 已变化表示有更新写者，旧读者不得删除或复活该成员；删除路径不续期任何索引。
     */
    public boolean isRecoveryCandidateRemoved(String runId, long tenantId, long userId, long expectedDueAtMs) {
        try {
            Long removed = this.redis.execute(RECOVERY_REMOVE_SCRIPT, List.of(RECOVERY_DUE_INDEX),
                    String.valueOf(expectedDueAtMs), RunKeyScope.indexMember(tenantId, userId, runId));
            if (removed == null || removed <= 0L) {
                return false;
            }
            this.redis.execute(RECOVERY_REMOVE_SCRIPT, List.of(identityRecoveryDueKey(tenantId, userId)),
                    String.valueOf(expectedDueAtMs), runId);
            return true;
        } catch (Exception ex) {
            if (LogSampling.canAcquire("stale-recovery-candidate-cleanup")) {
                log.warn("stale recovery candidate cleanup failed runId={}", runId, ex);
            }
            return false;
        }
    }


    /**
     * 该状态是否走取消优先守卫：<b>一切非取消状态</b>（RUNNING / SUSPENDED / DONE / FAILED，
     * 含 {@code REJECTED} 归一）。
     *
     * <p>{@code CANCELLED} 自己的写不受守卫限制（幂等重写取消态照常落库）；其它状态在
     * "当前快照已是取消态"时一律拒写 —— 这就是"任何状态写入均不得从 CANCELLED 转出"的判据。
     */
    private static boolean isGuardedStatus(String status) {
        return !Objects.equals(RunSnapshot.CANCELLED, status);
    }

    /**
     * 拒写后的 fence 复核（只服务诊断）：fence 已推进到 {@code epoch} 之上时返回该值。
     *
     * <p>为什么只能在冷路径上复核：{@link #FENCED_TERMINAL_SET_SCRIPT} 把"fence 陈旧"与"当前快照已是
     * 取消态"合成同一个返回码，拒写原因因此不可分辨。这里用一次单键 {@code GET} 事后区分 ——
     * fence 大于本次 epoch 时，脚本的第一处判据必然先命中，拒写原因就是陈旧 epoch。
     *
     * <p><b>读不出来 ⇒ {@code null}</b>（回退原有的合并日志）：复核只是可观测性增强，不得引入新异常、
     * 也不得改变"这一笔被拒"的结论。刻意不走 {@link #fenceEpoch}（它在读失败时 fail-closed 抛异常并记
     * 认领侧的 WARN，语义与这里的纯诊断用途不同）。
     */
    private Long fenceAheadOf(String runId, long epoch) {
        try {
            String raw = this.redis.opsForValue().get(fenceKey(runId));
            if (raw == null) {
                return null;
            }
            long fence = Long.parseLong(raw);
            return fence > epoch ? Long.valueOf(fence) : null;
        } catch (Exception ex) {
            if (LogSampling.canAcquire("fence-ahead-probe-failed")) {
                log.warn("fence-ahead probe failed runId={} epoch={} (reason stays merged)", runId, epoch, ex);
            }
            return null;
        }
    }

    /**
     * plain SET 分支（{@code NEVER_HELD} 且设施自证正常）的旁路观测（M2）。
     *
     * <p>不持租却要写、而 {@code ai:fence:run:<runId>} 已经推进到更高 epoch —— 典型成因是
     * "本实例从未参与这一轮的租约，但轮次已被别处接管过"。按"从未持租 + 设施正常 ⇒ 原普通写"
     * 仍照写（单实例/无租约语义路径不能被旁路观测挡死），但这种情况值得 WARN：它意味着这一笔写回
     * 在语义上属于"没有续跑权的写"。
     *
     * <p><b>注意</b>：{@code LOST} / {@code UNAVAILABLE} 在 {@link #save} 入口就已返回，到不了这里；
     * 本方法只服务"确实没有租约语义"的那条分支。
     */
    private void warnIfFenceIsAhead(String runId) {
        try {
            String fence = this.redis.opsForValue().get(fenceKey(runId));
            if (fence == null || Long.parseLong(fence) <= 0L) {
                return;
            }
            // R6：按 runId 节流 —— 被推进过 fence 的轮在降级路径上可能每笔写回都走到这里，
            // 逐笔 WARN 会把日志淹掉。首次 WARN（现场只需要知道"这个轮有过一次"），其后 DEBUG。
            if (CollectionUtils.size(fenceAheadWarned) > FENCE_AHEAD_WARNED_CAP) {
                fenceAheadWarned.clear();
            }
            if (fenceAheadWarned.add(runId)) {
                log.warn("lease-less write runId={}: fence advanced to epoch={} (write allowed without lease; no "
                        + "resume-authority semantics; check lease view if this is a stale write after owner change)", runId, fence);
            } else {
                if (log.isDebugEnabled()) {
                    log.debug("lease-less write runId={}: fence still epoch={} (already warned for this run; demoted to debug)", runId, fence);
                }
            }
        } catch (Exception ex) {
            // 旁路观测失败不影响写回（E3 的可用性优先）
            if (LogSampling.canAcquire("fence-read")) {
                log.warn("fence read failed runId={}", runId, ex);
            }
        }
    }

    /**
     * fence 写：{@code fence ≤ epoch} 才写（并把 fence 推到 epoch）；返回 false = 陈旧写被拒。
     */
    private boolean isFencedSet(String runId, String json, long epoch, String state) {
        return isFencedSet(runId, json, epoch, state, null);
    }

    private boolean isFencedSet(String runId, String json, long epoch, String state, ClaimToken claim) {
        Duration ttl = ttlFor(runId);
        try {
            Long result = this.redis.execute(FENCED_SET_SCRIPT,
                    List.of(runKey(runId), fenceKey(runId), runStateKey(runId), claimKeyForRun(runId)), json,
                    String.valueOf(epoch), String.valueOf(ttl.toMillis()), state, claimExpected(claim));
            return result != null && result > 0L;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to write run snapshot " + runId, ex);
        }
    }

    /**
     * 取消优先终态的持租写：fence 校验与 {@link #fencedSet} 逐字相同，外加"当前快照已是取消态 ⇒ 拒写"
     * （状态键优先、缺失才 {@code cjson} 解析快照，见 {@link #FENCED_TERMINAL_SET_SCRIPT}）。
     *
     * @return false = 陈旧 epoch <b>或</b> 当前快照是取消态（两者都不落库、不改索引）
     */
    private boolean isFencedTerminalSet(String runId, String json, long epoch, String state) {
        return isFencedTerminalSet(runId, json, epoch, state, null);
    }

    private boolean isFencedTerminalSet(String runId, String json, long epoch, String state, ClaimToken claim) {
        Duration ttl = ttlFor(runId);
        try {
            Long result = this.redis.execute(FENCED_TERMINAL_SET_SCRIPT,
                    List.of(runKey(runId), fenceKey(runId), runStateKey(runId), claimKeyForRun(runId)), json,
                    String.valueOf(epoch), String.valueOf(ttl.toMillis()), state, claimExpected(claim));
            return result != null && result > 0L;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to write run snapshot " + runId, ex);
        }
    }

    /**
     * 取消优先终态的无租约写（E3 plain 分支）：同一原子步内"当前快照已是取消态 ⇒ 拒写"，否则写快照
     * 并把轻量状态键一并刷新（同 TTL）。不持租的路径没有别的原状态检查：守卫先读状态键、
     * 缺失才解析快照，因此状态键缺失时仍按快照判据收敛。
     *
     * <p>也服务 FAILED（失败出口三条共用 {@link #saveTerminalUnlessCancelled}）。
     *
     * @return false = 当前快照是取消态（不落库、不改索引）
     * @throws AiStateUnavailableException 脚本没有返回结果（无法证明这一笔已被守卫判定）
     */
    private boolean isTerminalSetIfNotCancelled(String runId, String json, String state) {
        return isTerminalSetIfNotCancelled(runId, json, state, null);
    }

    private boolean isTerminalSetIfNotCancelled(String runId, String json, String state, ClaimToken claim) {
        Duration ttl = ttlFor(runId);
        Long result = this.redis.execute(TERMINAL_SET_IF_NOT_CANCELLED_SCRIPT,
                List.of(runKey(runId), runStateKey(runId), claimKeyForRun(runId)), json,
                String.valueOf(ttl.toMillis()), state, claimExpected(claim));
        if (result == null) {
            // 生产脚本恒回 0/1；null = 脚本没有执行/没有结论。此时既不能证明取消守卫通过，
            // 也不能把"没判"折成成功；禁止普通 SET 兜底，交给调用方按未知结局处理。
            throw new AiStateUnavailableException(
                    "Terminal set script returned no result runId=" + runId + " state=" + state);
        }
        return result > 0L;
    }

    // ── session → current 轮索引（T2b-D#1；体验优化，不是正确性依赖） ─────────

    /**
     * 记录"该 session 当前挂起可重建的轮"：{@code SET ai:session:current:<sessionId> <runId>}，
     * TTL 对齐会话内容 TTL（口子 + 2h，默认 26h）—— 挂起期由 {@code ConfirmGate} 心跳续期
     * （与快照/归档同寿）。<b>P2-3</b>：不再用会话锁的 10m —— 进程崩溃后索引与挂起态同寿，
     * 重启后仍能定位到那一轮；自然过期（26h 无活动）后才由
     * {@code GET /api/ai/runs/current} 返回明确空态（三分支语义之一）。
     *
     * <p>
     * <b>约束</b>：不承诺同 session 多页签共享 —— 索引只覆盖
     * "挂起可重建"场景，且以"最后一次挂起"为准。
     */
    public void markSessionCurrent(String sessionId, String runId) {
        if (sessionId == null || runId == null) {
            return;
        }
        try {
            this.redis.opsForValue().set(sessionCurrentKey(sessionId), runId, sessionCurrentTtl());
            markActiveRun(sessionId, runId, System.currentTimeMillis());
        } catch (Exception ex) {
            log.warn("session->current index write failed sessionId={} runId={}", sessionId, runId, ex);
        }
    }

    /**
     * 索引键名（诊断/取证可直读）。会话级键带身份段（{@link TenantKeyScope}），单键命令无 tag。
     */
    public String sessionCurrentKey(String sessionId) {
        return TenantKeyScope.scoped(SESSION_CURRENT_PREFIX, sessionId);
    }

    /**
     * 会话→活跃轮有序索引键名（{@code ai:session:active:<tenantId>:<userId>:<sessionId>}，ZSET）。
     */
    public String sessionActiveKey(String sessionId) {
        return TenantKeyScope.scoped(SESSION_ACTIVE_PREFIX, sessionId);
    }

    /**
     * 记一次活跃（N1）：{@code ZADD ai:session:active:<sessionId> <nowMs> <runId>} + 续期。
     *
     * <p><b>单键 Lua 原子</b>（性能/可靠性专项）：{@code ZADD} 与 {@code PEXPIRE} 拆成两条命令时，
     * 进程死在两步之间会留下<b>无 TTL 的活跃索引</b>（永久候选 + 永不消失的键）。脚本只碰这一个
     * 会话级键（不带 hash tag ⇒ 同槽），Cluster 下不引入 {@code CROSSSLOT}。
     *
     * <p>索引只是"终态后回指"的候选排序面：写失败/设施不支持时降级为 {@code SMEMBERS + 快照}
     * 的完整候选读取，不影响任何正确性。
     */
    private void markActiveRun(String sessionId, String runId, long atMs) {
        if (StringUtils.isBlank(sessionId) || runId == null) {
            return;
        }
        String key = sessionActiveKey(sessionId);
        try {
            Long applied = this.redis.execute(SESSION_ACTIVE_TOUCH_SCRIPT, List.of(key), runId,
                    String.valueOf(atMs), String.valueOf(sessionCurrentTtl().toMillis()));
            if (applied == null) {
                // 脚本没被执行（替身/包装层未建模）：退回两步式，语义仍以"成员 + TTL"为准。
                ZSetOperations<String, String> active = this.redis.opsForZSet();
                if (active == null) {
                    return;
                }
                active.add(key, runId, atMs);
                this.redis.expire(key, sessionCurrentTtl());
            }
        } catch (Exception ex) {
            if (LogSampling.canAcquire("active-run-index-maintenance")) {
                log.warn("active run index maintenance failed sessionId={} runId={}", sessionId, runId, ex);
            }
        }
    }

    /**
     * 从活跃索引摘掉一轮（幂等；终态 / 回收都调，失败只降级）。
     */
    private void forgetActiveRun(String sessionId, String runId) {
        if (StringUtils.isBlank(sessionId) || runId == null) {
            return;
        }
        try {
            ZSetOperations<String, String> active = this.redis.opsForZSet();
            if (active != null) {
                active.remove(sessionActiveKey(sessionId), runId);
            }
        } catch (Exception ex) {
            if (LogSampling.canAcquire("active-run-index-cleanup")) {
                log.warn("active run index cleanup failed sessionId={} runId={}", sessionId, runId, ex);
            }
        }
    }

    /**
     * 活跃索引的倒序候选（纯 runId，不反序列化快照）。
     *
     * @return {@code null} = 索引不可用或为空（设施不支持 / 键被淘汰 ⇒ 调用方回退完整候选读取）
     */
    private Set<ZSetOperations.TypedTuple<String>> activeRunOrder(String sessionId) {
        try {
            ZSetOperations<String, String> active = this.redis.opsForZSet();
            if (active == null) {
                return null;
            }
            Set<ZSetOperations.TypedTuple<String>> ordered = active.reverseRangeWithScores(sessionActiveKey(sessionId),
                    0, -1);
            return CollectionUtils.isEmpty(ordered) ? null : ordered;
        } catch (Exception ex) {
            if (LogSampling.canAcquire("active-run-index-read")) {
                log.warn("active run index read failed sessionId={} (falling back to the session run index)", sessionId, ex);
            }
            return null;
        }
    }

    /**
     * 本会话所有非终态 runId（记忆窗口/压缩的裁剪 pin）。
     *
     * <h2>轻量读取 + 批量（性能/可靠性专项）</h2>
     * 若只读整份快照（对每个候选 {@code get(runId)}，整窗 {@code messageJson} 反序列化成对象图），
     * 只为回答"是不是终态"，代价过大。本方法改为：
     * <ol>
     * <li><b>一次 Cluster 安全 pipeline</b> 读候选的轻量状态键 {@code ai:runstate:<runId>}
     *     （不同 runId 落在不同槽也没关系：Lettuce 集群管道按槽分派，脚本/命令都不跨键，
     *     <b>不引入 {@code CROSSSLOT}</b>）；</li>
     * <li>状态键缺失（写失败 / 被淘汰）的候选，<b>再一段 pipeline</b> 取快照原文，
     *     只流式读顶层 {@code status}，<b>不</b>物化消息；</li>
     * <li>终态 / 快照已不存在的候选从活跃 ZSET 摘掉（单键 {@code ZREM}，幂等）；</li>
     * <li>读不出来（批量面不可用 / 解析失败）一律<b>保守按活跃</b>：这个方法的错误方向是
     *     "多 pin 几条"，不是"把活轮裁掉"。</li>
     * </ol>
     */
    public Set<String> activeRunIds(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            return Set.of();
        }
        Set<String> candidates = new java.util.LinkedHashSet<>();
        Set<ZSetOperations.TypedTuple<String>> ordered = activeRunOrder(sessionId);
        boolean fromActiveIndex = ordered != null;
        if (ordered != null) {
            for (ZSetOperations.TypedTuple<String> tuple : ordered) {
                if (tuple.getValue() != null) {
                    candidates.add(tuple.getValue());
                }
            }
        } else {
            // 活跃轮候选只是裁剪 pin 的加速面：这里读失败不影响正确性，保持"空候选"的保守降级
            // （会话销毁面用同一方法时是 fail-closed，见 sessionRunIds）。
            try {
                candidates.addAll(sessionRunIds(sessionId));
            } catch (RuntimeException ex) {
                if (LogSampling.canAcquire("session-run-index-read")) {
                    log.warn("session->run index read failed sessionId={} (treating active candidates as empty)", sessionId, ex);
                }
            }
        }
        if (CollectionUtils.isEmpty(candidates)) {
            return Set.of();
        }
        List<String> ids = new ArrayList<>(candidates);
        RunLiteBatch batch = readRunLites(ids);
        Map<String, RunLite> statuses = batch.isAvailable() ? batch.lites() : Map.of();
        Set<String> active = new java.util.LinkedHashSet<>();
        List<String> stale = new ArrayList<>();
        for (String runId : ids) {
            RunLite lite = statuses.get(runId);
            if (lite == null) {
                lite = readRunLite(runId);
            }
            if (lite == RunLite.TERMINAL || lite == RunLite.GONE) {
                stale.add(runId);
                continue;
            }
            // ACTIVE / UNKNOWN：判不出来就按活跃（保守方向 = 多留一份历史，不少 pin 活轮）
            active.add(runId);
        }
        if (fromActiveIndex && CollectionUtils.isNotEmpty(stale)) {
            forgetActiveRuns(sessionId, stale);
        }
        return active;
    }

    /**
     * 批量摘除活跃索引成员（单键 {@code ZREM}；stale 清理失败只降级，不影响返回的活跃集合）。
     */
    private void forgetActiveRuns(String sessionId, List<String> runIds) {
        if (sessionId == null || CollectionUtils.isEmpty(runIds)) {
            return;
        }
        try {
            ZSetOperations<String, String> active = this.redis.opsForZSet();
            if (active != null) {
                active.remove(sessionActiveKey(sessionId), runIds.toArray());
            }
        } catch (Exception ex) {
            if (LogSampling.canAcquire("stale-active-run-cleanup")) {
                log.warn("stale active run member cleanup failed sessionId={} (next tick)", sessionId, ex);
            }
        }
    }

    /**
     * <b>严格、有界</b>读取会话活跃索引（会话销毁枚举专用）。
     *
     * <p>与 {@link #activeRunIds(String)} 的区别：本方法<b>不降级</b> —— 扫描异常、游标缺失、
     * 成员数超过 {@code maxRuns} 都抛 {@link AiStateUnavailableException}；空集只表示确实没有成员。
     * 使用 {@code ZSCAN} 分批读取，禁止 {@code ZRANGE 0 -1} 整键读取。上限由调用方传入，
     * 与 {@link #sessionRunIds(String, int)} 共用同一容量口径；会话销毁超限即整次中止。
     *
     * @param maxRuns 允许读取的成员上限（必须为正）
     */
    public Set<String> activeRunIdsStrict(String sessionId, int maxRuns) {
        if (StringUtils.isBlank(sessionId)) {
            return Set.of();
        }
        if (maxRuns < 1) {
            throw new IllegalArgumentException("maxRuns must be positive");
        }
        Set<String> members = new LinkedHashSet<>();
        ScanOptions options = ScanOptions.scanOptions().count(Math.min(maxRuns, 100)).build();
        try (Cursor<ZSetOperations.TypedTuple<String>> cursor =
                     this.redis.opsForZSet().scan(sessionActiveKey(sessionId), options)) {
            if (cursor == null) {
                throw new AiStateUnavailableException("Failed to scan session active index " + sessionId);
            }
            while (cursor.hasNext()) {
                ZSetOperations.TypedTuple<String> tuple = cursor.next();
                if (tuple != null && StringUtils.isNotBlank(tuple.getValue())) {
                    members.add(tuple.getValue());
                }
                if (CollectionUtils.size(members) > maxRuns) {
                    throw new AiStateUnavailableException("Session active index exceeds read limit " + sessionId);
                }
            }
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to scan session active index " + sessionId, ex);
        }
        return Set.copyOf(members);
    }

    /**
     * 判活用的轻量状态结论（见 {@link #readRunLites(List)}）。
     */
    private enum RunLite {

        /**
         * 非终态。
         */
        ACTIVE,
        /**
         * 终态（DONE / FAILED / CANCELLED，含 {@code REJECTED} 归一）。
         */
        TERMINAL,
        /**
         * 状态键与快照键都不在（索引里的死成员）。
         */
        GONE,
        /**
         * 读不出来/解析不了：调用方必须按活跃处理。
         */
        UNKNOWN

    }

    /**
     * <b>批量</b>读轻量状态：两段 Cluster 安全 pipeline（状态键 → 缺失者的快照原文）。
     *
     * @return {@code null} = 批量面不可用（替身/包装层未建模 pipeline），调用方回退逐条读
     */
    private RunLiteBatch readRunLites(List<String> runIds) {
        if (CollectionUtils.isEmpty(runIds)) {
            return new RunLiteBatch(true, Map.of());
        }
        List<String> stateKeys = new ArrayList<>(CollectionUtils.size(runIds));
        for (String runId : runIds) {
            stateKeys.add(runStateKey(runId));
        }
        PipelineRead stateRead = pipelineGet(stateKeys);
        if (!stateRead.isAvailable()) {
            return RunLiteBatch.absent();
        }
        List<Object> states = stateRead.values();
        Map<String, RunLite> out = new java.util.LinkedHashMap<>();
        List<Integer> missing = new ArrayList<>();
        for (int index = 0; index < CollectionUtils.size(runIds); index++) {
            String state = index < CollectionUtils.size(states) ? asString(states.get(index)) : null;
            if (StringUtils.isBlank(state)) {
                missing.add(index);
            } else {
                out.put(runIds.get(index), liteOf(state));
            }
        }
        if (CollectionUtils.isEmpty(missing)) {
            return new RunLiteBatch(true, out);
        }
        List<String> snapshotKeys = new ArrayList<>(CollectionUtils.size(missing));
        for (int index : missing) {
            snapshotKeys.add(runKey(runIds.get(index)));
        }
        PipelineRead snapshotRead = pipelineGet(snapshotKeys);
        if (!snapshotRead.isAvailable()) {
            for (int index : missing) {
                out.put(runIds.get(index), RunLite.UNKNOWN);
            }
            return new RunLiteBatch(true, out);
        }
        List<Object> snapshots = snapshotRead.values();
        for (int offset = 0; offset < CollectionUtils.size(missing); offset++) {
            String runId = runIds.get(missing.get(offset));
            String raw = offset < CollectionUtils.size(snapshots) ? asString(snapshots.get(offset)) : null;
            if (raw == null) {
                // 状态键与快照键都不在：索引里的死成员（可安全摘除）
                out.put(runId, RunLite.GONE);
                continue;
            }
            String status = topLevelStatus(raw);
            out.put(runId, status == null ? RunLite.UNKNOWN : liteOf(status));
        }
        return new RunLiteBatch(true, out);
    }

    private record RunLiteBatch(boolean isAvailable, Map<String, RunLite> lites) {
        private static RunLiteBatch absent() {
            return new RunLiteBatch(false, Map.of());
        }
    }

    /**
     * 单条轻量状态（批量面不可用时的降级路径；任何异常都折成 {@link RunLite#UNKNOWN}）。
     */
    private RunLite readRunLite(String runId) {
        try {
            String state = this.redis.opsForValue().get(runStateKey(runId));
            if (StringUtils.isNotBlank(state)) {
                return liteOf(state);
            }
            String raw = this.redis.opsForValue().get(runKey(runId));
            if (raw == null) {
                return RunLite.GONE;
            }
            String status = topLevelStatus(raw);
            return status == null ? RunLite.UNKNOWN : liteOf(status);
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("run-lite-read-failed")) {
                log.warn("run lite read failed runId={} (treated as unknown)", runId, ex);
            }
            return RunLite.UNKNOWN;
        }
    }

    /**
     * 一次 pipeline GET（字符串值）。不同键可以在不同槽：管道按槽分派、命令本身单键，
     * 因此 Cluster 安全（不引入 {@code CROSSSLOT}）。
     *
     * @return 与 {@code keys} 同序的结果；{@code null} = 管道未被执行（替身/包装层）
     */
    private PipelineRead pipelineGet(List<String> keys) {
        if (CollectionUtils.isEmpty(keys)) {
            return new PipelineRead(true, List.of());
        }
        try {
            List<Object> raw = this.redis.executePipelined((RedisCallback<Object>) connection -> {
                for (String key : keys) {
                    connection.stringCommands().get(key.getBytes(StandardCharsets.UTF_8));
                }
                return null;
            });
            return CollectionUtils.size(raw) < CollectionUtils.size(keys)
                    ? PipelineRead.absent() : new PipelineRead(true, raw);
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("batch-run-status-read")) {
                log.warn("batch run status read failed (falling back to per-run reads)", ex);
            }
            return PipelineRead.absent();
        }
    }

    private record PipelineRead(boolean isAvailable, List<Object> values) {
        private static PipelineRead absent() {
            return new PipelineRead(false, List.of());
        }
    }

    private static RunLite liteOf(String status) {
        return RunSnapshot.isTerminal(status) ? RunLite.TERMINAL : RunLite.ACTIVE;
    }

    /**
     * pipeline 结果的字符串化（{@code String} / {@code byte[]} 都接受；其它类型按其字符串形式）。
     */
    private static String asString(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String text) {
            return text;
        }
        if (raw instanceof byte[] bytes) {
            return org.apache.commons.codec.binary.StringUtils.newStringUtf8(bytes);
        }
        return String.valueOf(raw);
    }

    /**
     * 会话→全部 runId 的轻量索引键名（{@code ai:session:runs:<tenantId>:<userId>:<sessionId>}）。
     */
    public String sessionRunsKey(String sessionId) {
        return TenantKeyScope.scoped(SESSION_RUNS_PREFIX, sessionId);
    }

    /**
     * 按<b>记录身份</b>拼会话→run 索引键（快照写入/补写用；不依赖当前线程上下文）。
     *
     * <p>无身份上下文 = 失败（不生成无身份会话索引）。
     */
    private String sessionRunsKey(String sessionId, long tenantId, long userId) {
        if (!TenantKeyScope.hasIdentity(tenantId, userId)) {
            throw new IllegalArgumentException("session->run index requires explicit tenant/user; anonymous keys are forbidden");
        }
        return TenantKeyScope.scoped(SESSION_RUNS_PREFIX, tenantId, userId, sessionId);
    }

    /**
     * 本会话候选 runId（只读，不触发全量快照反序列化）。
     *
     * <p><b>fail-closed</b>：读失败抛 {@link AiStateUnavailableException}，调用方（会话销毁）
     * 必须整次中止 —— 本索引与 session:active、gate/current 共同构成 purge 候选面，且无全局
     * {@code ai:runs} 回退，把"读不出来"当成"没有轮次"会静默漏删。
     * 空集只表示确实没有成员（新会话 / 索引已过期）。
     */
    public Set<String> sessionRunIds(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            return Set.of();
        }
        try {
            Set<String> members = this.redis.opsForSet().members(sessionRunsKey(sessionId));
            return CollectionUtils.isEmpty(members) ? Set.of() : Set.copyOf(members);
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.C1_RUN_INDEX_PRUNE, ex);
            throw new AiStateUnavailableException("Failed to read session->run index sessionId=" + sessionId, ex);
        }
    }

    /**
     * 有界读取会话 run 索引；超过上限或读取失败均由调用方失败关闭。
     */
    public Set<String> sessionRunIds(String sessionId, int maxRuns) {
        if (StringUtils.isBlank(sessionId)) {
            return Set.of();
        }
        if (maxRuns < 1) {
            throw new IllegalArgumentException("maxRuns must be positive");
        }
        Set<String> members = new LinkedHashSet<>();
        ScanOptions options = ScanOptions.scanOptions().count(Math.min(maxRuns, 100)).build();
        try (Cursor<String> cursor = this.redis.opsForSet().scan(sessionRunsKey(sessionId), options)) {
            if (cursor == null) {
                throw new AiStateUnavailableException("Failed to scan session->run index " + sessionId);
            }
            while (cursor.hasNext()) {
                String runId = cursor.next();
                if (StringUtils.isNotBlank(runId)) {
                    members.add(runId);
                }
                if (CollectionUtils.size(members) > maxRuns) {
                    throw new AiStateUnavailableException("Session run index exceeds read limit " + sessionId);
                }
            }
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to scan session->run index " + sessionId, ex);
        }
        return Set.copyOf(members);
    }

    /**
     * 续期：仅当值仍是自己这一轮的 runId 才续期（同会话锁 watchdog 语义）。
     *
     * <p><b>MI2</b>：比较与 {@code PEXPIRE} 落在同一条单键 Lua（{@link #SESSION_CURRENT_CAS_PEXPIRE_SCRIPT}）
     * —— 先前的 {@code GET → 比较 → EXPIRE} 在两者之间被同会话新轮换掉 current 时，会把<b>新轮</b>的
     * TTL 续掉。前面的 {@code GET} 只作快路径（值明显不是自己就不必发脚本），正确性由脚本内的
     * 比较兜底；TTL 仍是 {@code app.ai.session-ttl}，异常降级口径不变（debug 后返回）。
     */
    public void renewSessionCurrent(String sessionId, String runId) {
        if (sessionId == null || runId == null) {
            return;
        }
        try {
            String key = sessionCurrentKey(sessionId);
            String value = this.redis.opsForValue().get(key);
            if (!Objects.equals(runId, value)) {
                return;
            }
            this.redis.execute(SESSION_CURRENT_CAS_PEXPIRE_SCRIPT, List.of(key), runId,
                    String.valueOf(sessionCurrentTtl().toMillis()));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("session-current-index-renew")) {
                log.warn("session->current index renew failed sessionId={} runId={}", sessionId, runId, ex);
            }
        }
    }

    /**
     * 续期"会话 → 全部 runId"索引（{@code ai:session:runs:<...>:<sessionId>}）。
     *
     * <p>为什么需要它：这个索引负责 purge 的终态轮发现，与 session:active、gate/current 共同构成
     * 候选面，且无全局 {@code ai:runs} 回退；它的 TTL 由写入路径和明确用户读侧的
     * 续期路径推进。ConfirmGate 后台心跳不调用本方法，避免把进程存活冒充成用户活动。
     *
     * <p><b>单键 SISMEMBER + PEXPIRE Lua</b>（Cluster 安全；不引入 {@code CROSSSLOT}）：只有 runId
     * 仍是成员才续期，不为无关 run 续期，也不重建已消失的索引。身份取<b>当前线程上下文</b>；
     * 恢复型入口没有请求身份时用四参重载把<b>记录身份</b>显式带进来。失败按采样 WARN 留痕。
     *
     * @param sessionId 会话 id
     * @param runId     该会话下的一轮（用于成员归属校验与日志）
     */
    public void renewSessionRunsIndex(String sessionId, String runId) {
        TenantUser identity = RequestContextUtils.currentOrNull();
        renewSessionRunsIndex(sessionId, runId, identity == null ? 0L : identity.tenantId(),
                identity == null ? 0L : identity.userId());
    }

    /**
     * 按<b>记录身份</b>续期会话→run 索引（恢复/续租线程等无请求上下文的路径用）。
     *
     * @param tenantId 记录身份租户（必须可用：{@code 0} 拼键即失败）
     * @param userId   记录身份用户
     */
    public void renewSessionRunsIndex(String sessionId, String runId, long tenantId, long userId) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(runId) || this.redis == null) {
            return;
        }
        try {
            this.redis.execute(SESSION_RUNS_RENEW_SCRIPT, List.of(sessionRunsKey(sessionId, tenantId, userId)),
                    runId, String.valueOf(sessionCurrentTtl().toMillis()));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("session-run-index-renew")) {
                log.warn("session->run index renew failed sessionId={} runId={}", sessionId, runId, ex);
            }
        }
    }

    /**
     * 当前轮终态后回指同会话仍活跃的最新一轮；没有才删除，且只处理仍指向自己的索引。
     *
     * <p><b>N1</b>：先查活跃有序索引（按最近一次活跃倒序），确认队首那一份快照仍活跃即可回指；
     * 索引不可用/为空（写失败 / 键被淘汰）才一次性回退 {@code SMEMBERS + 逐个快照} 口径，并把命中的
     * 活跃轮回填进索引。语义不变：仍是"同会话仍活跃的最新 run"
     * （{@code updatedAtMs} 最大；同毫秒平手时 SUSPENDED 优先）。
     *
     * <p><b>MI1</b>：fast-path 与完整候选回退的<b>最终写</b>统一走单键 Lua compare-and-write ——
     * 只有 current 仍等于本 runId 才删除（无 fallback）或 SET fallback；若已被同会话新轮换成别的
     * runId 则不写（前面那次 {@code GET} 只用于跳过昂贵的回退计算，不作为写入判据）。
     * 脚本只碰 current 单键（活跃 ZSET 不进同一 Lua：跨槽），SET 的 TTL 仍是
     * {@code app.ai.session-ttl}；CAS 失败时也不回填活跃索引。
     */
    public void clearSessionCurrent(String sessionId, String runId) {
        if (sessionId == null || runId == null) {
            return;
        }
        try {
            String key = sessionCurrentKey(sessionId);
            // 终态轮先摘出活跃索引（幂等）：即使索引当前指向别人，也不该把已终态的轮留在候选里。
            forgetActiveRun(sessionId, runId);
            String value = this.redis.opsForValue().get(key);
            if (!Objects.equals(runId, value)) {
                return;
            }
            Set<ZSetOperations.TypedTuple<String>> ordered = activeRunOrder(sessionId);
            if (ordered != null) {
                RunSnapshot fallback = newestActive(sessionId, ordered, runId);
                if (fallback == null) {
                    isDeleteSessionCurrentIfOwned(key, runId);
                } else {
                    isSetSessionCurrentIfOwned(key, runId, fallback.getRunId());
                }
                return;
            }
            RunSnapshot fallback = fallbackActiveRun(sessionId, runId);
            if (fallback == null) {
                isDeleteSessionCurrentIfOwned(key, runId);
            } else if (isSetSessionCurrentIfOwned(key, runId, fallback.getRunId())) {
                // 回填：下一次终态就能走单次确认的快路径（不再 SMEMBERS + N 份快照）。
                // <b>只在回填真的写成功后才做</b>（MI1）：CAS 失败说明 current 已归新轮，
                // 这时再把 fallback 塞进活跃索引就等于替一条已经不是 current 的轮记活跃。
                markActiveRun(sessionId, fallback.getRunId(), fallback.getUpdatedAtMs());
            }
        } catch (Exception ex) {
            if (LogSampling.canAcquire("session-current-index-clear")) {
                log.warn("session->current index clear failed sessionId={} runId={}", sessionId, runId, ex);
            }
        }
    }

    /**
     * relay 使用的<b>严格变体</b>：不吞异常，返回"current 是否已不再指向本 run"。
     *
     * <p>与 {@link #clearSessionCurrent(String, String)} 的区别只有失败口径：读当前索引、读活跃候选、
     * CAS 删除/回填任一步失败都向上抛（{@link AiStateUnavailableException} 或 Redis 运行时异常），
     * 由 {@link TerminalOutboxRelay} 保留 outbox 重试；绝不把"没确认"包装成成功。
     *
     * @return true = current 已删除或已回指他轮（无需再处理）；false = CAS 后仍指向本 run
     */
    public boolean clearSessionCurrentStrict(String sessionId, String runId) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(runId)) {
            return true;
        }
        String key = sessionCurrentKey(sessionId);
        String current = this.redis.opsForValue().get(key);
        if (!Objects.equals(runId, current)) {
            return true;
        }
        forgetActiveRun(sessionId, runId);
        RunSnapshot fallback = strictFallbackActiveRun(sessionId, runId);
        if (fallback == null) {
            isDeleteSessionCurrentIfOwned(key, runId);
        } else if (isSetSessionCurrentIfOwned(key, runId, fallback.getRunId())) {
            markActiveRun(sessionId, fallback.getRunId(), fallback.getUpdatedAtMs());
        }
        return !Objects.equals(runId, this.redis.opsForValue().get(key));
    }

    /**
     * 严格回退候选读取：索引读失败直接抛；候选快照读失败也直接抛（不猜"没有活跃轮"）。
     */
    private RunSnapshot strictFallbackActiveRun(String sessionId, String runId) {
        Set<String> index = sessionRunIds(sessionId);
        RunSnapshot fallback = null;
        for (String candidateId : index) {
            if (Objects.equals(runId, candidateId)) {
                continue;
            }
            RunSnapshot candidate = get(candidateId);
            if (candidate == null || (!Objects.equals(RunSnapshot.SUSPENDED, candidate.getStatus())
                    && !Objects.equals(RunSnapshot.RUNNING, candidate.getStatus()))) {
                continue;
            }
            if (fallback == null || candidate.getUpdatedAtMs() > fallback.getUpdatedAtMs()
                    || (candidate.getUpdatedAtMs() == fallback.getUpdatedAtMs()
                    && Objects.equals(RunSnapshot.SUSPENDED, candidate.getStatus())
                    && !Objects.equals(RunSnapshot.SUSPENDED, fallback.getStatus()))) {
                fallback = candidate;
            }
        }
        return fallback;
    }

    private RunSnapshot fallbackActiveRun(String sessionId, String runId) {
        // ===== 回退：SMEMBERS + 逐个快照（current 索引缺失时）=====
        Set<String> index;
        try {
            index = sessionRunIds(sessionId);
        } catch (RuntimeException ex) {
            log.warn("post-terminal session->current recheck failed sessionId={} runId={} (keeping index; not guessing active run)",
                    sessionId, runId, ex);
            return null;
        }
        RunSnapshot fallback = null;
        for (String candidateId : index) {
            if (Objects.equals(runId, candidateId)) {
                continue;
            }
            RunSnapshot candidate = get(candidateId);
            if (candidate == null || (!Objects.equals(RunSnapshot.SUSPENDED, candidate.getStatus())
                    && !Objects.equals(RunSnapshot.RUNNING, candidate.getStatus()))) {
                continue;
            }
            if (fallback == null || candidate.getUpdatedAtMs() > fallback.getUpdatedAtMs()
                    || (candidate.getUpdatedAtMs() == fallback.getUpdatedAtMs()
                    && Objects.equals(RunSnapshot.SUSPENDED, candidate.getStatus())
                    && !Objects.equals(RunSnapshot.SUSPENDED, fallback.getStatus()))) {
                fallback = candidate;
            }
        }
        return fallback;
    }

    /**
     * 单键 CAS 删除 session→current（MI1）：current 仍等于 {@code expectedRunId} 才删。
     *
     * @return true = 本次确实删掉了；false = current 已换成他轮（不动作）
     */
    private boolean isDeleteSessionCurrentIfOwned(String key, String expectedRunId) {
        Long deleted = this.redis.execute(SESSION_CURRENT_CAS_DELETE_SCRIPT, List.of(key), expectedRunId);
        return deleted != null && deleted > 0L;
    }

    /**
     * 单键 CAS 回填 session→current（MI1）：current 仍等于 {@code expectedRunId} 才写 fallback，
     * TTL 与会话同寿（脚本内 {@code SET ... PX}）。
     *
     * @return true = 本次确实写入；false = current 已换成他轮（不动作）
     */
    private boolean isSetSessionCurrentIfOwned(String key, String expectedRunId, String fallbackRunId) {
        Long written = this.redis.execute(SESSION_CURRENT_CAS_SET_SCRIPT, List.of(key), expectedRunId, fallbackRunId,
                String.valueOf(sessionCurrentTtl().toMillis()));
        return written != null && written > 0L;
    }

    /**
     * 在活跃索引的倒序候选里找"最新且仍活跃"的一轮（N1）。
     *
     * <p>按分数分组：同毫秒平手时 SUSPENDED 优先（比较器口径固定）；只有当前分组确实没有
     * 活跃轮时才看下一组 —— 快照反序列化只发生在真正被检查到的候选上。快照读失败向上抛，由
     * {@link #clearSessionCurrent} 保留原索引（读不出来不猜）。
     */
    private RunSnapshot newestActive(String sessionId, Set<ZSetOperations.TypedTuple<String>> ordered,
                                     String excludeRunId) {
        List<String> tied = new ArrayList<>();
        Double tieScore = null;
        for (ZSetOperations.TypedTuple<String> entry : ordered) {
            String candidateId = entry == null ? null : entry.getValue();
            if (candidateId == null) {
                continue;
            }
            double score = ObjectUtils.getIfNull(entry.getScore(), 0d);
            if (tieScore == null || score != tieScore) {
                RunSnapshot picked = pickActive(sessionId, tied, excludeRunId);
                if (picked != null) {
                    return picked;
                }
                tied.clear();
                tieScore = score;
            }
            if (!Objects.equals(excludeRunId, candidateId)) {
                tied.add(candidateId);
            }
        }
        return pickActive(sessionId, tied, excludeRunId);
    }

    /**
     * 同一分数分组内挑一个活跃轮：SUSPENDED 优先，否则第一份活跃快照；stale 成员顺手摘掉。
     */
    private RunSnapshot pickActive(String sessionId, List<String> candidateIds, String excludeRunId) {
        RunSnapshot running = null;
        for (String candidateId : candidateIds) {
            if (Objects.equals(excludeRunId, candidateId)) {
                continue;
            }
            RunSnapshot candidate = get(candidateId);
            if (candidate == null || (!Objects.equals(RunSnapshot.SUSPENDED, candidate.getStatus())
                    && !Objects.equals(RunSnapshot.RUNNING, candidate.getStatus()))) {
                forgetActiveRun(sessionId, candidateId);
                continue;
            }
            if (Objects.equals(RunSnapshot.SUSPENDED, candidate.getStatus())) {
                return candidate;
            }
            if (running == null) {
                running = candidate;
            }
        }
        return running;
    }

    /**
     * 该 session 当前挂起轮的 runId（null = 无索引：从未挂起 / 已终态清除 / TTL 过期）。
     */
    public String sessionCurrentRunId(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        try {
            return this.redis.opsForValue().get(sessionCurrentKey(sessionId));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("session-current-index-read")) {
                log.warn("session->current index read failed sessionId={}", sessionId, ex);
            }
            return null;
        }
    }

    /**
     * 索引 TTL = <b>会话内容 TTL</b>（口子 + 2h，默认 26h）—— 与快照/归档/待决同寿。
     *
     * <p>取值不复用 claim/run lease 等短互斥窗口的 TTL：这些 TTL 只约束"一轮的互斥窗口"，
     * 不是"进程死后索引该活多久"。进程在挂起期崩溃后，心跳随进程一起停摆；
     * 索引若只活一个短窗口，就会比同轮的快照/归档（26h）先消失，
     * 重启后的 {@code GET /api/ai/runs/current} 于是报"无当前轮"——正是"索引孤儿"。
     * 取值因此与会话同寿：仅明确用户读侧的续期路径调用
     * {@link #renewSessionCurrent(String, String)}，ConfirmGate 后台心跳不调用；轮落到终态由
     * {@link #clearSessionCurrent(String, String)} 主动删除。
     */
    private Duration sessionCurrentTtl() {
        return this.properties.getEffectiveSessionContentTtl();
    }

    /**
     * 读一轮快照（{@code ai:run:{c:<escaped-conversationId>}:<runId>}）。
     *
     * <p><b>显式要求身份</b>（B3c·R31）：run 级键只按 runId 自带的会话槽拼，不再含身份；
     * 无身份线程必须先建立身份作用域，否则直接失败，不得读共享会话槽记录。读到记录后仍按
     * 记录身份复核（{@link #readSnapshot}）。
     *
     * <h2>异常分类（P1-1）</h2>
     * <ul>
     * <li><b>Redis 调用失败</b>（断连/超时/命令被拒）⇒ {@link AiStateUnavailableException}
     * （{@code AI_REDIS_UNAVAILABLE} ⇒ 全局处理器回 <b>503</b>，客户端可重试）。这条 GET 曾写在
     * {@code try} 之外，一次 Redis 抖动会让 {@code /events/{runId}} 与 {@code /runs/current} 的第一跳
     * 直接落到兜底 handler 变成 <b>500</b> —— 服务端故障被报成"不可重试"的错误；</li>
     * <li><b>值损坏</b>（JSON 解析失败）仍抛 {@link IllegalStateException}：那是数据问题，
     * 报成"稍后重试"只会让前端无意义地重试。两类必须分开，不能一个 catch 全兜；</li>
     * <li>键不存在返回 {@code null}（"没有这一轮"不是故障）。</li>
     * </ul>
     *
     * <p>与同类读口（{@code pendingRaw} / {@code decidedStatus} / {@code fenceEpoch}）的分类保持一致；
     * {@link AiStateUnavailableException} is-a {@code IllegalStateException}，既有 catch 分支不受影响。
     */
    public RunSnapshot get(String runId) {
        TenantUser identity = RequestContextUtils.require();
        return readSnapshot(runKey(runId), runId, identity);
    }

    /**
     * <b>显式身份读口</b>：键由 runId 的会话槽拼，身份只用于记录归属复核，不读线程上下文。
     *
     * <p>为什么需要它：恢复型入口（定时链、启动扫描、取消收尾重试）在无身份线程上，
     * {@link #get(String)} 会因缺少身份直接失败。显式身份读口把身份变成<b>入参</b>
     * （来自索引成员 / 交棒时的记录身份 / 信封），读与身份不再互相依赖。
     *
     * <p>归属复核与 {@link #get(String)} 同口径（记录身份必须等于给定身份，否则按不存在处理）；
     * 但给定身份<b>不可用</b>时直接拒绝（{@link IllegalArgumentException}）—— 显式读口没有"无身份"
     * 这种合法形态，缺身份必须 fail-closed，不存在可退的命名空间。
     */
    public RunSnapshot get(String runId, long tenantId, long userId) {
        if (!RunIdentityScope.isUsable(tenantId, userId)) {
            throw new IllegalArgumentException("Explicit-identity reads require a valid recorded identity (tenantId>0 and userId>0, or system -1): "
                    + tenantId + "/" + userId + " runId=" + runId);
        }
        return readSnapshot(runScopedKey(RUN_PREFIX, runId), runId,
                new TenantUser(tenantId, userId));
    }

    /**
     * 按索引成员读快照（成员自带身份；不是复合成员 ⇒ 无归属，返回 {@code null}）。
     */
    public RunSnapshot get(RunKeyScope.IndexRef ref) {
        if (ref == null) {
            return null;
        }
        return get(ref.runId(), ref.tenantId(), ref.userId());
    }

    private RunSnapshot readSnapshot(String key, String runId, TenantUser expected) {
        String raw;
        try {
            raw = this.redis.opsForValue().get(key);
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to read run snapshot " + runId + " (Redis unavailable)", ex);
        }
        if (raw == null) {
            return null;
        }
        RunSnapshot snapshot;
        try {
            snapshot = SNAPSHOT_READER.readValue(raw);
        } catch (Exception ex) {
            // 值损坏 = 数据问题，不是依赖不可用：保持 IllegalStateException（不得转成 503）
            throw new IllegalStateException("Failed to read run snapshot " + runId, ex);
        }
        // 归属复核（纵深防御）：键面只按会话槽共享，这里再按记录里的身份复核，
        // 拒绝"键对了但记录不是我的"与"无归属快照进入身份读路径"。
        if (expected != null && !Objects.equals(expected, recordIdentityOf(snapshot))) {
            log.warn("snapshot owner mismatch runId={} (recorded identity differs from expected): treating "
                    + "as absent; unowned/foreign snapshots must not enter the identity read path", runId);
            return null;
        }
        return snapshot;
    }

    /**
     * 记录里的身份；身份不可用（字段缺失 / 0 / 负值）返回 {@code null}。
     */
    private static TenantUser recordIdentityOf(RunSnapshot snapshot) {
        if (snapshot == null || !RunIdentityScope.isUsable(snapshot.getTenantId(), snapshot.getUserId())) {
            return null;
        }
        return new TenantUser(snapshot.getTenantId(), snapshot.getUserId());
    }

    /**
     * <b>轻量状态读取</b>：{@code ai:runstate:<runId>} 优先；缺失（写失败/被淘汰）才读快照原文并
     * 流式取顶层 {@code status}（不物化 {@link RunSnapshot}）。
     *
     * <p>为什么需要它：判活（续租存活判据、活跃轮候选）只关心一个状态串。直接
     * {@link #get(String)} 会把整窗 {@code messageJson} 反序列化成对象图 —— 在续租线程上每 10s
     * 一拍、在每次记忆合并里对每个候选付一次。状态键与快照在<b>同一条写 Lua</b> 里落库，因此
     * 两者不会分叉；状态键缺失时回退快照，两条路径因此同判据。
     *
     * @return 状态串；两者都不在（轮次已删除/已过期）或读不出来返回 {@code null}
     * （<b>null 是"不可知/不存在"，调用方不得当成"未取消"或"非终态"的证明</b>）
     */
    public String runStatus(String runId) {
        if (StringUtils.isBlank(runId)) {
            return null;
        }
        if (this.redis == null) {
            // 进程内替身（InMemoryRunStore）：没有状态键面，退回被覆写的快照读口。
            try {
                RunSnapshot snapshot = get(runId);
                return snapshot == null ? null : snapshot.getStatus();
            } catch (RuntimeException ex) {
                log.warn("in-memory run status read failed runId={} (reported as unknown)", runId, ex);
                return null;
            }
        }
        try {
            String state = this.redis.opsForValue().get(runStateKey(runId));
            if (StringUtils.isNotBlank(state)) {
                return state;
            }
            String raw = this.redis.opsForValue().get(runKey(runId));
            return raw == null ? null : topLevelStatus(raw);
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("run-lite-state-read")) {
                log.warn("run lite state read failed runId={} (treating as unknown)", runId, ex);
            }
            return null;
        }
    }

    /**
     * 续租/判活用的<b>轻量非终态判据</b>（与 {@code ResilientChatService} / {@code RecoveryCoordinator}
     * 的同名私有判据同口径，但不再反序列化整份快照）。
     *
     * <ul>
     * <li>状态键命中 ⇒ 按状态串判终态；</li>
     * <li>状态键缺失 ⇒ 快照原文的顶层 {@code status}（状态键是 best-effort 加速面）；</li>
     * <li>快照<b>不存在</b>（轮次已被销毁）⇒ {@code false}（按终态处理，别再为空轮续租）；</li>
     * <li>读失败/解析失败 ⇒ {@code true}（保守：一次 Redis 抖动不得让续租自己放弃租约 ——
     *     误判为假会提前放掉一个正在跑的轮的续跑权）。</li>
     * </ul>
     *
     * @param identity 本轮记录身份（不可用 = 无法定位这一轮的键，保守视为仍活跃）
     */
    public boolean isSnapshotNotTerminal(String runId, TenantUser identity) {
        if (StringUtils.isBlank(runId)) {
            return false;
        }
        if (identity == null) {
            // 身份不可确认：没有可读的键，保守回答"仍活跃"（不主动放掉一个可能还在跑的轮）。
            return true;
        }
        if (this.redis == null) {
            // 进程内替身（InMemoryRunStore）：没有状态键面，退回被覆写的快照读口（判据一致）。
            try {
                RunSnapshot snapshot = get(runId, identity.tenantId(), identity.userId());
                return snapshot != null && !RunSnapshot.isTerminal(snapshot.getStatus());
            } catch (RuntimeException ex) {
                log.warn("in-memory snapshot terminal check failed runId={} (treated as not terminal)", runId, ex);
                return true;
            }
        }
        try {
            String stateKey = runScopedKey(RUN_STATE_PREFIX, runId);
            String state = this.redis.opsForValue().get(stateKey);
            if (StringUtils.isNotBlank(state)) {
                return !RunSnapshot.isTerminal(state);
            }
            String snapshotKey = runScopedKey(RUN_PREFIX, runId);
            String raw = this.redis.opsForValue().get(snapshotKey);
            if (raw == null) {
                return false;
            }
            String status = topLevelStatus(raw);
            // status 缺失 = 结构异常（缺省字段按 RUNNING 处理）：按"仍活跃"保守处理。
            return status == null || !RunSnapshot.isTerminal(status);
        } catch (RuntimeException ex) {
            log.warn("snapshot terminal check failed runId={} (treated as not terminal)", runId, ex);
            return true;
        }
    }

    /**
     * 当前线程身份下的 {@link #isSnapshotNotTerminal(String, TenantUser)}。
     */
    public boolean isSnapshotNotTerminal(String runId) {
        return isSnapshotNotTerminal(runId, RequestContextUtils.currentOrNull());
    }

    /**
     * 流式读<b>顶层</b> {@code status}（不构造对象图、不读 {@code messageJson}）。
     *
     * <p>只认顶层字段名：嵌套对象（{@code context} 等）里的同名字段会被 {@code skipChildren} 跳过。
     * 解析失败 / 顶层不是对象 / {@code status} 缺失或不是字符串 ⇒ {@code null}（调用方按"不可知"处理）。
     */
    private String topLevelStatus(String rawJson) {
        try (JsonParser parser = AiJsonUtils.OBJECT_MAPPER.getFactory().createParser(rawJson)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return null;
            }
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                if (Objects.equals("status", name)) {
                    return value == JsonToken.VALUE_STRING ? parser.getText() : null;
                }
                parser.skipChildren();
            }
            return null;
        } catch (Exception ex) {
            if (LogSampling.canAcquire("top-level-status-parse-failed")) {
                log.warn("snapshot status parse failed jsonChars={} (reported as unknown)",
                        StringUtils.length(rawJson), ex);
            }
            return null;
        }
    }

    /**
     * <b>快照归属的轻量读取（RT-28 成本收口）</b>：只回答"这一轮属于哪个会话"，<b>不</b>物化
     * {@link RunSnapshot}。
     *
     * <h2>为什么不能先 {@link #get(String)} 再读 sessionId</h2>
     * {@code ai:runs} 的成员可能是<b>海量无关轮次</b>。{@code get()} 会把整份快照（含整窗
     * {@code messageJson} 的每一条消息）反序列化成对象图 —— 会话销毁的"索引缺口复核"要为每个无关
     * 轮次付出这份 CPU/内存（O(总轮次 × 快照大小)），而真正要判的只是一个字段。
     *
     * <p>本方法只取<b>原始 JSON</b> 并<b>流式</b>扫描<b>顶层</b>字段：找到 {@code sessionId} 立即返回
     * （它在序列化顺序里紧跟 {@code runId}，通常只解析几十字节），不构造任何消息对象。
     * 只认顶层字段名（按嵌套深度判断），因此 {@code context} 里同名的键不会被误当成归属。
     *
     * <h2>四态与失败口径（调用方必须 fail-closed）</h2>
     * <ul>
     * <li>{@link SnapshotOwner.State#ATTRIBUTED}：读到字符串型顶层 {@code sessionId}；</li>
     * <li>{@link SnapshotOwner.State#MISSING}：<b>键已消失</b>（索引里的死成员）—— 这是"没有快照"，
     *     与"有快照但读不出归属"必须区分：销毁侧对点名（会话门/当前轮索引）的死成员保留
     *     {@code UNKNOWN}/active 语义，对其余死成员跳过；</li>
     * <li>{@link SnapshotOwner.State#ABSENT}：键在、JSON 合法，但<b>没有可用的 sessionId</b>
     *     （字段缺失，或显式 {@code null}）—— 只能"无法归属"，<b>不得</b>因此把它当死成员
     *     删掉 16 键（那可能是他会话、甚至本会话的老轮次），也不得断言"属于别的会话"；</li>
     * <li>{@link SnapshotOwner.State#UNREADABLE}：Redis 读失败、JSON 坏值、或 {@code sessionId}
     *     存在但不是字符串/不是 null（数字/对象/数组…）—— <b>不得</b>当作"另一个会话"
     *     （那会漏删本会话的键），也不得当"本会话"（那可能删到他会话）。枚举侧必须中止，复核侧记
     *     可重试错误。</li>
     * </ul>
     *
     * <p>不抛异常：判定必须总能给出结论（与 {@code authority} 同姿态）；错误事实放进返回值，
     * 由调用方折算成"中止枚举/可重试错误"。
     */
    public SnapshotOwner snapshotOwner(String runId) {
        if (StringUtils.isBlank(runId)) {
            return SnapshotOwner.missing();
        }
        String raw;
        try {
            raw = this.redis.opsForValue().get(runKey(runId));
        } catch (RuntimeException ex) {
            log.warn("snapshot owner read failed runId={} (treating as unreadable; caller must fail closed)", runId, ex);
            return SnapshotOwner.unreadable();
        }
        if (raw == null) {
            return SnapshotOwner.missing();
        }
        try {
            return topLevelOwner(raw);
        } catch (Exception ex) {
            // 坏值 = 数据问题：不得猜成"他会话"，交给调用方中止/记可重试错误。
            log.warn("snapshot bad value runId={} (owner unreadable; caller must fail closed)", runId, ex);
            return SnapshotOwner.unreadable();
        }
    }

    /**
     * 顶层 {@code sessionId} 的归属判定（流式；只认顶层字段名，因此 {@code context} 里的同名键不会被误读）。
     *
     * <p>四态映射：字符串 ⇒ {@code ATTRIBUTED}；字段缺失或 {@code null} ⇒ {@code ABSENT}；
     * 非字符串非 null（数字/对象/数组/布尔）⇒ {@code UNREADABLE}（结构不符 RunSnapshot：
     * 不得把这类值强转成字符串后再静默当"他会话"跳过）；顶层不是 JSON 对象 ⇒ {@code UNREADABLE}。
     */
    private SnapshotOwner topLevelOwner(String rawJson) throws java.io.IOException {
        try (JsonParser parser = AiJsonUtils.OBJECT_MAPPER.getFactory().createParser(rawJson)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return SnapshotOwner.unreadable();
            }
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                if (Objects.equals("sessionId", name)) {
                    if (value == JsonToken.VALUE_STRING) {
                        return SnapshotOwner.attributed(parser.getText());
                    }
                    if (value == JsonToken.VALUE_NULL) {
                        return SnapshotOwner.absent();
                    }
                    return SnapshotOwner.unreadable();
                }
                // 只跳过当前字段的子树：嵌套对象里的同名键不会被误读成归属。
                parser.skipChildren();
            }
            return SnapshotOwner.absent();
        }
    }

    /**
     * 快照归属读取结果（四态，见 {@link #snapshotOwner(String)}）。
     *
     * @param state     见 {@link State}
     * @param sessionId 仅 {@link State#ATTRIBUTED} 时非空
     */
    public record SnapshotOwner(State state, String sessionId) {

        /**
         * 归属读取的四种结论。
         */
        public enum State {

            /**
             * 读到字符串型顶层 sessionId。
             */
            ATTRIBUTED,
            /**
             * 键在、JSON 合法但没有可用 sessionId（字段缺失/显式 null）：无法归属。
             */
            ABSENT,
            /**
             * 键已消失（索引里的死成员）。
             */
            MISSING,
            /**
             * 读失败、坏值、或 sessionId 不是字符串/不是 null：不可知（调用方必须 fail-closed）。
             */
            UNREADABLE

        }

        static SnapshotOwner attributed(String sessionId) {
            return new SnapshotOwner(State.ATTRIBUTED, sessionId);
        }

        static SnapshotOwner absent() {
            return new SnapshotOwner(State.ABSENT, null);
        }

        static SnapshotOwner missing() {
            return new SnapshotOwner(State.MISSING, null);
        }

        static SnapshotOwner unreadable() {
            return new SnapshotOwner(State.UNREADABLE, null);
        }

    }

    /**
     * 池饱和回滚：删掉本轮<b>需要同生同死</b>的 16 个业务状态键。
     *
     * <p><b>不是"这一轮的全部键"</b>：{@code ai:beat:<runId>}（心跳戳）、
     * {@code ai:activity:<runId>}（业务活动锚点）与 {@code ai:cancel:{c:<escaped-conversationId>}:<runId>}（取消标志）刻意不在其中
     * —— 前两者是观测/判据面（裸前缀、单键命令）、后者要活到驱动线程看见它，各自按 TTL 走；
     * {@code ai:lock:* }（taskId 维度）更不在，资源锁的寿命与 run 的生死无关。
     *
     * <p><b>删后语义 = 原子性恢复</b>：16 键全部带 {@code {c:<escaped-conversationId>}} tag ⇒ 同槽 ⇒
     * 这一条 {@code DEL} 在真集群里是"一条命令、原子生效"。注意这不是"不加 tag 就会 CROSSSLOT"——
     * 真实 Lettuce 的 {@code del(Iterable)} 会按槽分区、<b>静默拆成 N 条</b>，故障形态是
     * <b>原子性丢失</b>（删到一半崩 = 半截状态），不是报错；测试替身对多键跨槽抛异常比真客户端更严，
     * 属刻意选择（把"悄悄不原子"变成可见的红）。
     *
     * <p>16 键 = 快照 / 轻量状态 / 待决 / 认领 / 台账 / 幂等索引 / seq / 事件 Stream / 续跑租约 /
     * fence / req 位 / 决策 guard / <b>取号计数器</b> / UI 快照 / UI 快照版本 / 终态 outbox。
     * UI 恢复面（{@code ai:uisnap:}、{@code ai:uiver:}）与终态 outbox（{@code ai:termout:}）随轮次同生同死，
     * 避免刷新读到一条已回收轮次的旧快照或永远无法 relay 的 outbox。
     * 取号计数器是 per-run 计数器（无业务语义，但不删就会随轮次永久留存）；轻量状态键必须与快照同生同死，
     * 否则删除后残留的状态串会让同 id 的新一轮被判成旧状态。
     */
    public void deleteRun(String runId) {
        deleteRun(runId, RequestContextUtils.require());
    }

    /**
     * 按<b>记录身份</b>删除这一轮的键族（系统路径：会话销毁、租户注销）。
     *
     * <p>键名由 runId 的会话槽拼出（16 键），身份只用于<b>记录归属复核</b>。因此删除前必须读取
     * 实际记录并比对记录身份：用错身份时不得 DEL 共享会话槽键，否则会删掉别人的轮次。
     * 本重载把身份做成入参（来自记录/索引成员），并对不匹配<b>响亮失败</b>：
     * <ul>
     * <li>身份不可用（{@code 0/0}）⇒ {@link IllegalArgumentException}（缺身份 fail-closed，不得静默 no-op 或按其它身份删除）；</li>
     * <li>记录存在但归属 ≠ 给定身份 ⇒ {@link IllegalStateException}（不得静默 no-op，更不得删共享槽键）；</li>
     * <li>记录已不在（重复销毁/已过期）⇒ 按给定身份删自己槽位的残留键（幂等）。</li>
     * </ul>
     */
    public void deleteRun(String runId, long tenantId, long userId) {
        if (!RunIdentityScope.isUsable(tenantId, userId)) {
            throw new IllegalArgumentException("Run deletion requires a valid recorded identity (tenantId>0 and userId>0, or system -1): "
                    + tenantId + "/" + userId + " runId=" + runId);
        }
        deleteRun(runId, new TenantUser(tenantId, userId));
    }

    /**
     * 按索引成员删除这一轮的键族（成员自带身份）。
     */
    public void deleteRun(RunKeyScope.IndexRef ref) {
        if (ref == null) {
            throw new IllegalArgumentException("Run deletion requires identity embedded in the index member; identity must not be guessed from runId");
        }
        deleteRun(ref.runId(), ref.tenantId(), ref.userId());
    }

    private void deleteRun(String runId, TenantUser identity) {
        if (identity == null) {
            throw new IllegalArgumentException("Run deletion requires an identity runId=" + runId);
        }
        RunSnapshot snapshot = readForDelete(runId, identity);
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
            deleteRunKeys(runId, snapshot, identity);
        }
    }

    /**
     * 删除前的归属读取：直接读共享会话槽里的实际记录（<b>不做 owner 过滤</b>），
     * 再用记录身份与删除身份比对。
     * <ul>
     * <li>读取失败 ⇒ WARN+Throwable 后<b>原样重抛</b>，禁止进入删除（归属不可确认）；</li>
     * <li>快照存在但无记录身份 ⇒ {@link IllegalStateException}（归属不可确认）；</li>
     * <li>记录存在但归属 ≠ 删除身份 ⇒ {@link IllegalStateException}；</li>
     * <li>只有实际读取结果为“快照不存在”才允许幂等清理残留键。</li>
     * </ul>
     */
    private RunSnapshot readForDelete(String runId, TenantUser identity) {
        RunSnapshot snapshot;
        try {
            snapshot = readSnapshot(runKey(runId), runId, null);
        } catch (RuntimeException ex) {
            log.warn("pre-delete snapshot read failed runId={} (refusing deletion: ownership cannot be confirmed)",
                    runId, ex);
            throw ex;
        }
        if (snapshot == null) {
            return null;
        }
        TenantUser owner = recordIdentityOf(snapshot);
        if (owner == null) {
            throw new IllegalStateException("Refusing to delete runId=" + runId
                    + ": snapshot exists without a recorded identity; ownership cannot be confirmed");
        }
        if (!Objects.equals(identity, owner)) {
            throw new IllegalStateException("Refusing identity " + identity + " to delete a run it does not own runId=" + runId
                    + " (recordOwner=" + owner + "): run keys are conversation-scoped; deletion with the wrong identity "
                    + "would delete the shared slot");
        }
        return snapshot;
    }

    private void deleteRunKeys(String runId, RunSnapshot snapshot, TenantUser identity) {
        // 先放掉本进程持有的租约：删键之后脚本再比对就会扑空，进程内视图会成为幽灵所有权
        releaseRunLease(runId);
        // 节流自愈的进程内状态随删除清理（身份取删除身份；无身份时退回记录身份）。
        long repairTenantId = identity != null ? identity.tenantId()
                : (snapshot == null ? 0L : snapshot.getTenantId());
        long repairUserId = identity != null ? identity.userId() : (snapshot == null ? 0L : snapshot.getUserId());
        forgetRunIndexRepair(repairTenantId, repairUserId, runId);
        // B23L1 批②a：租约 / fence / req 位 / decided guard 同属"本轮的全部键"——
        // 留着它们会让下一轮同 id 的运行继承前任的 fence 与决策（且 fence 只增不减 ⇒ 新租约写不进去）。
        // 批③a：幂等索引随台账一起删（索引是台账的指针，台账没了它只会指向空气）。
        // C65：台账的计数用元数据投影（~meta:<index>）就在这个索引 HASH 里 —— 随同一把键删净，
        // 不需要额外的键，也不会破坏 deleteRun 的"一条 DEL、同槽、原子"契约。
        // 注意：ai:lock:*（LeaseKeys，按 taskId 记）**不在这里** —— 资源锁的寿命与 run 的生死无关，
        // 由 app.ai.lease.resource-ttl 自清；在轮次回收里删锁会把别人的业务互斥一起放掉。
        // 16 键全部带 {c:<escaped-conversationId>} tag ⇒ 同槽 ⇒ 这一条 DEL 在 Cluster 下
        // 仍是"一条命令、原子生效"（跨槽的 DEL 会被客户端拆成 N 条，原子性随之消失）。
        // 取号计数器与 fence 必须一起删：留下计数器而删掉 fence 只是浪费一个键；反过来（删计数器留 fence）
        // 才会让下一任租约从 1 起算、被残留的 fence 拒死 —— 所以两者在同一条命令里。
        // 轻量状态键随快照一起删：残留状态串会让同 id 的新一轮按旧状态被判活/判终态。
        this.redis.delete(List.of(runKey(runId), runStateKey(runId), pendingKey(runId), claimKey(runId),
                ledgerKey(runId), idemKey(runId), seqKey(runId), xeventsKey(runId), runLeaseKey(runId),
                fenceKey(runId), reqKey(runId), decidedKey(runId), runLeaseEpochKey(runId),
                uiSnapshotKey(runId), uiSnapshotVersionKey(runId), terminalOutboxKey(runId)));
        // 全局索引成员是复合成员（{@code tenantId/userId/runId}）：只摘<b>本身份这一条</b>，
        // 同 runId 的其它租户/用户成员原样保留。
        // 16 键已经删成功时，索引清理失败<b>不得</b>把整次删除报成失败（会误报"16 键删除失败"并
        // 把已删净的轮次重新 deferred）。stale 成员由 prune / 恢复面按快照缺失跳过，best-effort 即可。
        if (!isCleanupRunIndexesPipelined(runId, snapshot, identity)) {
            cleanupRunIndexesSeparately(runId, snapshot, identity);
        }
    }

    private boolean isCleanupRunIndexesPipelined(String runId, RunSnapshot snapshot, TenantUser identity) {
        List<IndexRemoval> zsetRemovals = new ArrayList<>(4);
        if (identity != null) {
            zsetRemovals.add(new IndexRemoval(RECOVERY_DUE_INDEX, RunKeyScope.indexMember(identity, runId)));
            zsetRemovals.add(new IndexRemoval(identityRecoveryDueKey(identity.tenantId(), identity.userId()), runId));
            zsetRemovals.add(new IndexRemoval(runListIndexKey(identity.tenantId(), identity.userId()), runId));
        }
        String sessionId = snapshot == null ? null : snapshot.getSessionId();
        String sessionRunsKey = null;
        if (StringUtils.isNotBlank(sessionId)) {
            zsetRemovals.add(new IndexRemoval(sessionActiveKey(sessionId), runId));
            long tenantId = identity == null ? snapshot.getTenantId() : identity.tenantId();
            long userId = identity == null ? snapshot.getUserId() : identity.userId();
            sessionRunsKey = sessionRunsKey(sessionId, tenantId, userId);
        }
        if (CollectionUtils.isEmpty(zsetRemovals) && sessionRunsKey == null) {
            return true;
        }
        int operationCount = CollectionUtils.size(zsetRemovals) + (sessionRunsKey == null ? 0 : 1);
        try {
            String runsKey = sessionRunsKey;
            List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
                for (IndexRemoval removal : zsetRemovals) {
                    connection.zSetCommands().zRem(removal.key().getBytes(StandardCharsets.UTF_8),
                            removal.member().getBytes(StandardCharsets.UTF_8));
                }
                if (runsKey != null) {
                    connection.setCommands().sRem(runsKey.getBytes(StandardCharsets.UTF_8),
                            runId.getBytes(StandardCharsets.UTF_8));
                }
                return null;
            });
            return CollectionUtils.size(results) >= operationCount;
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("pipelined-run-index-cleanup")) {
                log.warn("pipelined run index cleanup failed runId={} (using separate cleanup)", runId, ex);
            }
            return false;
        }
    }

    private void cleanupRunIndexesSeparately(String runId, RunSnapshot snapshot, TenantUser identity) {
        if (identity != null) {
            try {
                this.redis.opsForZSet().remove(RECOVERY_DUE_INDEX, RunKeyScope.indexMember(identity, runId));
                this.redis.opsForZSet().remove(identityRecoveryDueKey(identity.tenantId(), identity.userId()), runId);
                this.redis.opsForZSet().remove(runListIndexKey(identity.tenantId(), identity.userId()), runId);
            } catch (Exception ex) {
                log.warn("run recovery/list index cleanup failed runId={} (stale member left to bounded reconcile)",
                        runId, ex);
            }
        }
        if (snapshot != null && StringUtils.isNotBlank(snapshot.getSessionId())) {
            forgetActiveRun(snapshot.getSessionId(), runId);
            long tenantId = identity == null ? snapshot.getTenantId() : identity.tenantId();
            long userId = identity == null ? snapshot.getUserId() : identity.userId();
            try {
                this.redis.opsForSet().remove(sessionRunsKey(snapshot.getSessionId(), tenantId, userId), runId);
            } catch (Exception ex) {
                log.warn("session->run index member cleanup failed sessionId={} runId={} (stale member left to TTL/reconcile)",
                        snapshot.getSessionId(), runId, ex);
            }
        }
    }

    private record IndexRemoval(String key, String member) {
    }

    // ── 续跑权租约（B23L1 批②a；RecoveryCoordinator 接线归批②b） ──────────────────

    /**
     * 抢本轮的续跑权租约（{@code ai:lease:run:{c:<escaped-conversationId>}:<runId>}，TTL = {@code app.ai.lease.ttl}）。
     *
     * <p>批②a 只建设施：先由 {@link RunStore#save} 的 fence 写与 {@link #claimExecution} 的 epoch 消费；
     * 批②b 把 {@code ConfirmGate.maybeTriggerResume} / {@code RecoveryCoordinator} 的会话 claim 与
     * {@code ai:resume:lock:} 归并到这里（同一个键、同一套续租）。
     *
     * @return 拿到（含可重入）返回租约；被占用 / 无租约设施 / Redis 降级返回 empty
     */
    public Optional<LeaseService.Lease> tryAcquireRunLease(String runId) {
        return Optional.ofNullable(acquireRunLease(runId).lease());
    }

    /**
     * 抢本轮的续跑权租约（<b>三态</b>，I4）：无租约设施时也按 {@code UNAVAILABLE} 报；
     * 调用方必须先区分显式无租约设施装配与已配置设施故障，后者失败关闭。
     */
    public LeaseService.AcquireResult acquireRunLease(String runId) {
        // 走访问器而不是字段：子类/替身可以覆写 leaseService()（如 InMemoryRunStore）
        LeaseService facility = leaseService();
        if (facility == null) {
            return new LeaseService.AcquireResult(LeaseService.AcquireOutcome.UNAVAILABLE, null);
        }
        // 三键同槽（租约 / 计数器 / fence）：取号时与 fence 对账 ⇒ 计数器先死也能自愈。
        return facility.acquireFenced(runLeaseKey(runId), fenceKey(runId), this.properties.getLease().getTtl());
    }

    /**
     * 释放本实例持有的续跑租约（未持有则无操作）。
     */
    public void releaseRunLease(String runId) {
        if (this.leaseService == null) {
            return;
        }
        try {
            this.leaseService.isReleasedIfHeld(runLeaseKey(runId));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("resume-lease-release")) {
                log.warn("resume lease release failed runId={}", runId, ex);
            }
        }
    }

    /**
     * 本进程持有的续跑租约 epoch（0 = 未持有；fence 写判据）。
     */
    public long heldRunEpoch(String runId) {
        return this.leaseService == null ? 0L : this.leaseService.heldEpoch(runLeaseKey(runId));
    }

    /**
     * 本轮<b>写权限的权威判定</b>（续租 fencing 收口批）：{@code HELD / LOST / UNAVAILABLE / NEVER_HELD}。
     *
     * <p>这是 {@link #save}、出帧（{@code SseChatEmitter}）、认领（{@link #tryClaimExecution}）与
     * 台账（{@link #appendLedger}）共用的唯一判据 —— 四处各写一套 {@code epoch == 0} 判断，
     * 就会出现"快照拒写、但帧还在落档"的半只读状态。
     *
     * <p>无租约设施（单测/进程内替身/降级装配）⇒ {@code NEVER_HELD}（没有租约语义，保持原普通写）。
     */
    public LeaseService.LeaseAuthority runLeaseAuthority(String runId) {
        LeaseService facility = leaseService();
        if (facility == null) {
            return LeaseService.LeaseAuthority.NEVER_HELD;
        }
        LeaseService.LeaseAuthority authority = facility.authority(runLeaseKey(runId));
        // 替身/测试子类可能给出 null（"没意见"）：按"无租约语义"放行，不让判定本身 NPE。
        return ObjectUtils.getIfNull(authority, LeaseService.LeaseAuthority.NEVER_HELD);
    }

    /**
     * 只读拒绝的节流 WARN（每个 runId 第一条点名动作，其后 debug）。
     */
    private void warnReadOnly(String runId, LeaseService.LeaseAuthority authority, String action) {
        if (CollectionUtils.size(this.readOnlyWarned) > FENCE_AHEAD_WARNED_CAP) {
            this.readOnlyWarned.clear();
        }
        String detail = authority == LeaseService.LeaseAuthority.LOST
                ? "lease definitely lost (renew returned 0 / ownership check failed: another instance took over)"
                : "lease facility unavailable (cannot confirm ownership)";
        if (this.readOnlyWarned.add(runId)) {
            log.warn("resume authority read-only: refusing {} runId={} ({}). This instance no "
                            + "longer advances this run; recovery/takeover belongs to the new owner", action,
                    runId, detail);
        } else {
            if (log.isDebugEnabled()) {
                log.debug("resume authority read-only: refusing {} runId={} ({}; already warned for this run)", action, runId, detail);
            }
        }
    }

    /**
     * <b>写门前置（RT-21）</b>：{@code authority} 回答"本实例的租约视图还在不在"，但回答不了
     * "<b>fence 是否已被推进到更高 epoch</b>"。后者是第三种形态 —— 租约 TTL 到期、新实例接管并
     * 写过快照（fence=新 epoch），而本实例的续租还没到点（续租间隔内）时，本实例仍是
     * {@code HELD}：此时再落帧/写台账/取号，就是"旧驱动与新主人同时推进"。
     *
     * <p>判据 = {@code fence <= 本进程 epoch}（与 {@code tryClaimExecution} 的 I5 复核同源）。
     * {@code epoch == 0}（无租约设施 / 从没持租）保持 E3 的普通写语义，<b>不</b>读 fence。
     *
     * <p>fence 读不出来 ⇒ <b>不放行</b>（无法证明"我仍是主人"；与认领侧的 fail-closed 同口径）。
     *
     * <p><b>成本</b>：持租时每笔多一次单键 {@code GET}。出帧路径本来就有 XADD/INCR/PUBLISH
     * 数跳，这里换的是正确性（RT-21）；不为此加进程内缓存 —— 缓存窗口内的复用恰好会放过
     * 这段"HELD-but-fence-ahead"。
     *
     * <p><b>唯一写门</b>：本方法同时被 {@link com.example.configmgr.ai.run.ResilientChatService}
     * 的"答案面"写口（快照终态 / 记忆整窗）复用（RT-20）—— 帧、台账、序号、快照、记忆因此共享
     * 同一套判据，不会出现"快照拒写、但答案已经写回"的半只读状态。
     *
     * <p><b>claim 来源（B3d-d）</b>：claim 不再由调用方决定"带不带"，而是解析
     * {@link #claimFor(String)} 已注册的执行上下文 —— 入口预检之后，同一进程里的帧、快照、
     * 事实、工具认领、台账与结算都落在同一张 claim 上。
     */
    public boolean isWritePermitted(String runId, String action) {
        return isWritePermitted(runId, claimFor(runId), action);
    }

    /**
     * <b>组合写门</b>（B3d）：run lease（owner/fence）+ 会话 claim（ownerToken/fence）同时有效才可写。
     *
     * <p>{@code claim == null} 时取已注册执行上下文的 claim（{@link #claimFor(String)}）；
     * 两者都没有才退回"仅 run lease"的旧语义（取消/清理等无 claim 的写口）。
     * claim 为 LOST/UNAVAILABLE、期望 owner 已不持有、fence 不匹配或设施缺失，一律拒写（fail-closed）。
     */
    public boolean isWritePermitted(String runId, ClaimToken claim, String action) {
        if (!isRunLeaseWritePermitted(runId, action)) {
            return false;
        }
        ClaimToken effective = resolveClaimToken(runId, claim);
        if (effective == null) {
            return true;
        }
        return isClaimWritePermitted(runId, effective, action);
    }

    /**
     * 写口 claim 解析：调用方显式给的 claim 优先，其次取已注册执行上下文。
     *
     * <p>两者都为 {@code null} = 无会话 claim 的旧写口（仅 run lease）。claim 的正确性始终由
     * Redis 现值判定（{@link #isClaimWritePermitted}），本方法只决定"这一次写该拿哪个 token"。
     */
    private ClaimToken resolveClaimToken(String runId, ClaimToken claim) {
        return claim != null ? claim : claimFor(runId);
    }

    private boolean isRunLeaseWritePermitted(String runId, String action) {
        LeaseService.LeaseAuthority authority = runLeaseAuthority(runId);
        if (authority.isReadOnly()) {
            warnReadOnly(runId, authority, action);
            return false;
        }
        long epoch = heldRunEpoch(runId);
        if (epoch <= 0L) {
            return true;
        }
        long fence;
        try {
            fence = fenceEpoch(runId);
        } catch (RuntimeException ex) {
            warnFenceUnreadable(runId, action, ex);
            return false;
        }
        if (fence > epoch) {
            warnFenceStale(runId, action, epoch, fence);
            return false;
        }
        return true;
    }

    private boolean isClaimWritePermitted(String runId, ClaimToken claim, String action) {
        LeaseService facility = leaseService();
        if (facility == null) {
            log.warn("claim write gate rejected: lease facility unavailable runId={} action={}", runId, action);
            return false;
        }
        String conversationId;
        try {
            conversationId = RunIds.conversationIdOf(runId);
        } catch (IllegalArgumentException ex) {
            log.warn("claim write gate rejected: malformed runId={} action={}", runId, action);
            return false;
        }
        String claimKey = ClaimCoordinator.claimKey(conversationId);
        LeaseService.LeaseAuthority authority = facility.authority(claimKey, claim.ownerToken());
        if (authority.isReadOnly() || authority == LeaseService.LeaseAuthority.NEVER_HELD) {
            log.warn("claim write gate rejected: claim not owned runId={} action={} authority={}", runId, action, authority);
            return false;
        }
        java.util.Optional<LeaseService.Lease> held = facility.heldLease(claimKey, claim.ownerToken());
        if (held.isEmpty() || held.get().epoch() != claim.fence()) {
            log.warn("claim write gate rejected: stale claim token runId={} action={} expectedFence={} heldFence={}",
                    runId, action, claim.fence(), held.map(LeaseService.Lease::epoch).orElse(0L));
            return false;
        }
        return true;
    }

    /**
     * 组合写门在 Lua 侧的期望值：{@code <fence>|<ownerToken>}；无 claim 时为 {@code -}。
     */
    private static String claimExpected(ClaimToken claim) {
        return claim == null ? "-" : claim.fence() + "|" + claim.ownerToken();
    }

    private static String claimKeyForRun(String runId) {
        return ClaimCoordinator.claimKey(RunIds.conversationIdOf(runId));
    }

    public boolean permittedToWrite(String runId, String action) {
        return isWritePermitted(runId, action);
    }

    /**
     * fence 已越过本进程 epoch 的拒写留痕（每个 runId 一条 WARN，其后 debug）。
     */
    private void warnFenceStale(String runId, String action, long epoch, long fence) {
        if (CollectionUtils.size(this.fenceStaleWarned) > FENCE_AHEAD_WARNED_CAP) {
            this.fenceStaleWarned.clear();
        }
        if (this.fenceStaleWarned.add(runId)) {
            log.warn("resume authority stale: refusing {} runId={} (fence={} above local epoch={}: "
                    + "another instance took over; read-only recovery, no frames/ledger/seq)", action, runId, fence, epoch);
        } else {
            if (log.isDebugEnabled()) {
                log.debug("resume authority stale: refusing {} runId={} (fence={} > epoch={}; already warned for this run)", action, runId,
                        fence, epoch);
            }
        }
    }

    /**
     * fence 读不出来（Redis 抖动/不可用）⇒ 按"无法证明仍是主人"拒写，与认领侧 fail-closed 同口径。
     */
    private void warnFenceUnreadable(String runId, String action, RuntimeException ex) {
        if (CollectionUtils.size(this.fenceStaleWarned) > FENCE_AHEAD_WARNED_CAP) {
            this.fenceStaleWarned.clear();
        }
        if (LogSampling.canAcquire("resume-authority-unconfirmed")) {
            log.warn("resume authority unconfirmed: refusing {} runId={} (fence read failed; treating as unconfirmed)", action, runId, ex);
        }
    }

    /**
     * 租约设施（可观测/批②b 接线用；无租约设施时为 null）。
     */
    public LeaseService leaseService() {
        return this.leaseService;
    }

    /**
     * 事件日志 Stream 键名（B23L1 批①；{@code ai:xevents:{c:<escaped-conversationId>}:<runId>}）。
     *
     * <p>写入/读取在 {@link RedisFrameStore}，它调的是同一个拼接口
     * （{@link #runScopedKey}({@code STREAM_PREFIX}, runId)）—— "写方（XADD/XRANGE）"与
     * "续期/删除方（本类）"必须逐字同键，否则长挂起时事件日志失去续期、{@code deleteRun} 删不到真键。
     */
    public String xeventsKey(String runId) {
        return runScopedKey(XEVENTS_PREFIX, runId);
    }

    /**
     * 请求面列表的<b>有界分页</b>（按 score 升序，{@code updatedAtMs} 小者在前）。
     *
     * <h2>为什么必须有界</h2>
     * 若对 {@code ai:runs:<t>:<u>} 做整键 {@code ZRANGE 0 -1}，再逐条读整份快照、待决与台账
     * 投影 —— 单次列表请求的代价会随用户全部轮次线性放大。现在单页最多
     * {@value #RUN_LIST_PAGE_MAX} 条（默认 {@value #RUN_LIST_PAGE_SIZE}），
     * 调用方必须原样使用返回的 {@link RunListPage#nextOffset()} 续页（不得按条目数推算）。
     *
     * <h2>死成员对账（不依赖恢复索引）</h2>
     * 本页成员逐个核对"快照键与轻量状态键是否都还在"：两者都不在 = 索引里的死成员（轮次已被
     * 回收/过期），按读取时的 score 做 <b>CAS 摘除</b>（{@code ZSCORE == expected} 才 {@code ZREM}），
     * 多实例并发/重复执行下幂等，也不会误删被并发刷新过的成员。权威快照仍存在的成员（含终态）
     * <b>不删</b>：列表是历史发现面，终态轮次也要能查到。对账失败不会改变本页读取区间：
     * {@code nextOffset} 仍按已读取的索引区间推进（失败的死成员只是留在索引里等下次对账），
     * 因此调用方不会原地重读。键级 TTL 只作兜底。
     *
     * <p>租户/用户隔离：只读写 {@code ai:runs:<tenantId>:<userId>} 与本身份下的 run 键，
     * 不扫描其它身份，也不信任线程上下文（身份是入参）。
     *
     * @param offset 从 0 开始的页偏移
     * @param limit  单页条数（非正取默认值，超过硬上限按上限截断）
     * @return 本页成员、生效的 {@code offset/limit} 与权威续页游标
     */
    public RunListPage runListPage(long tenantId, long userId, long offset, int limit) {
        if (!TenantKeyScope.hasIdentity(tenantId, userId)) {
            throw new IllegalArgumentException("Run list reads require a valid identity (tenantId>0 and userId>0, or system -1): "
                    + tenantId + "/" + userId);
        }
        int pageSize = effectiveRunListPageSize(limit);
        long start = Math.max(0L, offset);
        // offset 已接近 long 上界时 start + pageSize - 1 不可表示：返回空末页（不进 Redis）。
        if (start > Long.MAX_VALUE - (pageSize - 1L)) {
            return new RunListPage(List.of(), start, pageSize, start, true);
        }
        if (this.redis == null) {
            return new RunListPage(List.of(), start, pageSize, start, true);
        }
        Set<ZSetOperations.TypedTuple<String>> tuples;
        try {
            tuples = this.redis.opsForZSet().rangeWithScores(runListIndexKey(tenantId, userId), start, start + pageSize - 1L);
        } catch (RuntimeException ex) {
            // 读失败不是"没有轮次"：如实上抛（调用方/全局处理器给可重试错误），不得折成空列表。
            throw new AiStateUnavailableException("Failed to read run list index tenantId=" + tenantId
                    + " userId=" + userId + " offset=" + start, ex);
        }
        if (CollectionUtils.isEmpty(tuples)) {
            return new RunListPage(List.of(), start, pageSize, start, true);
        }
        List<RunListEntry> entries = new ArrayList<>(CollectionUtils.size(tuples));
        int removed = 0;
        for (ZSetOperations.TypedTuple<String> tuple : tuples) {
            String runId = tuple == null ? null : tuple.getValue();
            Double score = tuple == null ? null : tuple.getScore();
            if (StringUtils.isBlank(runId) || score == null) {
                continue;
            }
            if (isRunListMemberRemoved(tenantId, userId, runId, score.longValue())) {
                // 死成员不进本页：它的快照已不存在，逐条投影只会得到空条目。
                removed++;
                continue;
            }
            entries.add(new RunListEntry(runId, score.longValue()));
        }
        // 摘除后后续成员前移，下一页偏移要扣掉摘除数（否则会跳过等量成员）。
        long next = start + CollectionUtils.size(tuples) - removed;
        return new RunListPage(entries, start, pageSize, next, CollectionUtils.size(tuples) < pageSize);
    }

    /**
     * 当前线程身份的列表页（无身份 ⇒ 失败，不生成无身份读取）。
     */
    public RunListPage runListPage(long offset, int limit) {
        TenantUser current = RequestContextUtils.require();
        return runListPage(current.tenantId(), current.userId(), offset, limit);
    }

    /**
     * 列表索引成员对账：快照与轻量状态键都不存在 ⇒ 条件摘除（score CAS）。
     *
     * @return true = 本次确实摘除了一个死成员（用于校正下一页偏移）
     */
    private boolean isRunListMemberRemoved(long tenantId, long userId, String runId, long expectedScore) {
        try {
            boolean snapshotGone = !BooleanUtils.isTrue(this.redis.hasKey(
                    runScopedKey(RUN_PREFIX, runId)));
            boolean stateGone = !BooleanUtils.isTrue(this.redis.hasKey(
                    runScopedKey(RUN_STATE_PREFIX, runId)));
            if (!snapshotGone || !stateGone) {
                return false;
            }
            Long removed = this.redis.execute(RECOVERY_REMOVE_SCRIPT,
                    List.of(runListIndexKey(tenantId, userId)), String.valueOf(expectedScore), runId);
            return removed != null && removed > 0L;
        } catch (RuntimeException ex) {
            log.warn("run list dead-member reconcile failed tenantId={} userId={} runId={} (retry on a later page)",
                    tenantId, userId, runId, ex);
            return false;
        }
    }

    /**
     * 列表索引成员（runId 与读取时的 {@code updatedAtMs}）。
     */
    public record RunListEntry(String runId, long updatedAtMs) {
    }

    /**
     * 列表索引的一页（store 侧权威分页区间）。
     *
     * <p>{@code offset/limit} 是本次读取实际生效的起点与页大小（{@code limit} 已经过默认值与硬上限归一），
     * {@code nextOffset} 是下一页起点（已扣除本页成功摘除的死成员），{@code complete=true} 表示索引已到末尾。
     * 调用方必须原样使用 {@code nextOffset} 续页，不得按 {@code entries.size()} 推算。
     *
     * @param entries    本页成员（按 score 升序）
     * @param offset     本次读取的生效起点
     * @param limit      本次读取的生效页大小
     * @param nextOffset 下一页起点（{@code complete=false} 时有效；{@code complete=true} 时无意义）
     * @param complete   索引已到末尾
     */
    public record RunListPage(List<RunListEntry> entries, long offset, int limit, long nextOffset, boolean complete) {

        public RunListPage {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }

        /**
         * 本页 runId（保持读顺序）。
         */
        public List<String> runIds() {
            return this.entries.stream().map(RunListEntry::runId).toList();
        }

    }

    /**
     * 恢复候选：rawMember 保留原始 ZSET 成员（非法成员 ref=null，仍可 score-CAS defer）；
     * dueAtMs 是本次读取的 score，后续 defer/remove 必须用它做 CAS。
     */
    public record RecoveryCandidate(String rawMember, RunKeyScope.IndexRef ref, long dueAtMs) {

        public RecoveryCandidate(RunKeyScope.IndexRef ref, long dueAtMs) {
            this(ref == null ? null : RunKeyScope.indexMember(ref.tenantId(), ref.userId(), ref.runId()),
                    ref, dueAtMs);
        }
    }

    /**
     * 候选连同本次 score 返回；limit 归一为 1..{@value #RECOVERY_DUE_BATCH_MAX}。
     */
    public List<RecoveryCandidate> recoveryDueRecords(long nowMs, int limit) {
        if (this.redis == null) {
            return List.of();
        }
        int effective = Math.min(RECOVERY_DUE_BATCH_MAX, Math.max(1, limit));
        TenantUser current = RequestContextUtils.currentOrNull();
        String key = current == null ? RECOVERY_DUE_INDEX : identityRecoveryDueKey(current.tenantId(), current.userId());
        Set<ZSetOperations.TypedTuple<String>> members = this.redis.opsForZSet().rangeByScoreWithScores(key,
                Double.NEGATIVE_INFINITY, nowMs, 0, effective);
        if (CollectionUtils.isEmpty(members)) {
            return List.of();
        }
        List<RecoveryCandidate> out = new ArrayList<>(CollectionUtils.size(members));
        for (ZSetOperations.TypedTuple<String> tuple : members) {
            String member = tuple.getValue();
            Double score = tuple.getScore();
            if (member == null || score == null) {
                continue;
            }
            RunKeyScope.IndexRef ref = current == null ? RunKeyScope.parseIndexMember(member)
                    : new RunKeyScope.IndexRef(current.tenantId(), current.userId(), member);
            out.add(new RecoveryCandidate(member, ref, score.longValue()));
        }
        return out;
    }

    /**
     * 按到期 score + member 取下一页；同分成员按 ZSET 字典序续接，单次 Redis 读取最多 256 项。
     */
    public List<RecoveryCandidate> recoveryDueRecordsAfter(long nowMs, long afterDueAtMs, String afterMember, int limit) {
        if (this.redis == null || limit <= 0) {
            return List.of();
        }
        int pageLimit = Math.min(256, limit);
        TenantUser current = RequestContextUtils.currentOrNull();
        String key = current == null ? RECOVERY_DUE_INDEX : identityRecoveryDueKey(current.tenantId(), current.userId());
        if (afterMember == null) {
            Set<ZSetOperations.TypedTuple<String>> members = this.redis.opsForZSet().rangeByScoreWithScores(key,
                    Double.NEGATIVE_INFINITY, nowMs, 0, pageLimit);
            return recoveryCandidates(members, current, pageLimit);
        }
        List<RecoveryCandidate> out = new ArrayList<>(pageLimit);
        long offset = 0L;
        while (CollectionUtils.size(out) < pageLimit) {
            Set<ZSetOperations.TypedTuple<String>> members = this.redis.opsForZSet().rangeByScoreWithScores(key,
                    afterDueAtMs, afterDueAtMs, offset, 256);
            if (CollectionUtils.isEmpty(members)) {
                break;
            }
            offset += CollectionUtils.size(members);
            for (ZSetOperations.TypedTuple<String> tuple : members) {
                String member = tuple.getValue();
                Double score = tuple.getScore();
                if (member == null || score == null || member.compareTo(afterMember) <= 0) {
                    continue;
                }
                RunKeyScope.IndexRef ref = current == null ? RunKeyScope.parseIndexMember(member)
                        : new RunKeyScope.IndexRef(current.tenantId(), current.userId(), member);
                out.add(new RecoveryCandidate(member, ref, score.longValue()));
                if (CollectionUtils.size(out) == pageLimit) {
                    return out;
                }
            }
            if (CollectionUtils.size(members) < 256) {
                break;
            }
        }
        if (CollectionUtils.size(out) < pageLimit && afterDueAtMs < nowMs) {
            Set<ZSetOperations.TypedTuple<String>> members = this.redis.opsForZSet().rangeByScoreWithScores(key,
                    Math.nextUp((double) afterDueAtMs), nowMs, 0, pageLimit - CollectionUtils.size(out));
            out.addAll(recoveryCandidates(members, current, pageLimit - CollectionUtils.size(out)));
        }
        return out;
    }

    private List<RecoveryCandidate> recoveryCandidates(Set<ZSetOperations.TypedTuple<String>> members,
                                                       TenantUser current, int limit) {
        if (CollectionUtils.isEmpty(members) || limit <= 0) {
            return List.of();
        }
        List<RecoveryCandidate> out = new ArrayList<>(Math.min(CollectionUtils.size(members), limit));
        for (ZSetOperations.TypedTuple<String> tuple : members) {
            String member = tuple.getValue();
            Double score = tuple.getScore();
            if (member == null || score == null) {
                continue;
            }
            RunKeyScope.IndexRef ref = current == null ? RunKeyScope.parseIndexMember(member)
                    : new RunKeyScope.IndexRef(current.tenantId(), current.userId(), member);
            out.add(new RecoveryCandidate(member, ref, score.longValue()));
            if (CollectionUtils.size(out) == limit) {
                break;
            }
        }
        return out;
    }

    /**
     * TERMINAL_SETTLED 唯一清理判据：权威快照已终态且不存在未 relay completed 的 terminal outbox。
     * 快照缺失、非终态或 outbox 仍存在都不得清理；后台 Sweeper 与有界 prune 共用本判据。
     */
    public static boolean isTerminalSettled(RunSnapshot snapshot, TerminalOutboxState outbox) {
        return snapshot != null && RunSnapshot.isTerminal(snapshot.getStatus()) && outbox == null;
    }

    /**
     * 每拍最多 64 项，并以 ZSET 偏移轮转；只有 TERMINAL_SETTLED 才按 score CAS 清理，
     * 快照缺失/非法 member 保留并 defer，终态但 outbox 未 relay completed 的成员保留不动。
     */
    public int pruneRunIndex() {
        if (this.redis == null) {
            return 0;
        }
        try {
            Long cardinality = this.redis.opsForZSet().zCard(RECOVERY_DUE_INDEX);
            long total = ObjectUtils.getIfNull(cardinality, 0L);
            if (total == 0L) {
                this.recoveryReconcileOffset.set(0L);
                return 0;
            }
            long offset = this.recoveryReconcileOffset.get();
            if (offset >= total) {
                offset = 0L;
            }
            Set<ZSetOperations.TypedTuple<String>> members = this.redis.opsForZSet().rangeWithScores(
                    RECOVERY_DUE_INDEX, offset, Math.min(total - 1L, offset + RECOVERY_RECONCILE_BATCH - 1L));
            if (CollectionUtils.isEmpty(members)) {
                this.recoveryReconcileOffset.set(0L);
                return 0;
            }
            long nextOffset = offset + CollectionUtils.size(members);
            this.recoveryReconcileOffset.set(nextOffset >= total ? 0L : nextOffset);
            return pruneRecoveryMembers(members);
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.C1_RUN_INDEX_PRUNE, ex);
            log.warn("recovery due index bounded reconcile failed (retry next tick)", ex);
            return 0;
        }
    }

    private int pruneRecoveryMembers(Set<ZSetOperations.TypedTuple<String>> members) {
        int removed = 0;
        long now = System.currentTimeMillis();
        for (ZSetOperations.TypedTuple<String> tuple : members) {
            String member = tuple.getValue();
            Double score = tuple.getScore();
            if (member == null || score == null) {
                continue;
            }
            if (isRecoveryMemberPruned(member, score.longValue(), now)) {
                removed++;
            }
        }
        return removed;
    }

    private boolean isRecoveryMemberPruned(String member, long expectedScore, long now) {
        RunKeyScope.IndexRef ref = RunKeyScope.parseIndexMember(member);
        if (ref == null) {
            log.warn("recovery due member invalid deferred member={}", member);
            deferRecoveryMember(member, null, expectedScore, now + RECOVERY_DEFER_UNKNOWN_MS);
            return false;
        }
        RunSnapshot snapshot = get(ref.runId(), ref.tenantId(), ref.userId());
        if (snapshot == null) {
            log.warn("recovery due snapshot missing kept and deferred runId={}", ref.runId());
            deferRecoveryMember(member, ref, expectedScore, now + RECOVERY_DEFER_TRANSIENT_MS);
            return false;
        }
        if (!RunSnapshot.isTerminal(snapshot.getStatus())) {
            return false;
        }
        if (!isTerminalSettled(snapshot, readTerminalOutbox(ref.runId()))) {
            return false;
        }
        return isRecoveryCandidateRemoved(ref.runId(), ref.tenantId(), ref.userId(), expectedScore);
    }

    private void deferRecoveryMember(String member, RunKeyScope.IndexRef ref, long expectedScore,
                                     long nextDueAtMs) {
        long next = Math.max(nextDueAtMs, expectedScore + 1L);
        RecoveryCandidate candidate = new RecoveryCandidate(member, ref, expectedScore);
        if (!isRecoveryCandidateDeferred(candidate, next)) {
            log.info("recovery due member defer skipped (score changed) member={} expected={}", member, expectedScore);
        }
    }

    /**
     * 恢复扫描触发的一拍有界对账（创建路径与列表读取路径都不做全量或逐成员清理）。
     *
     * <p>这是恢复索引的清理入口；列表索引自身还有独立的入口（{@link #runListPage} 的分页死成员对账），
     * 两者都不是唯一清理入口，键级 TTL 仍作为兜底。
     */
    public void reconcileRecoveryIndexThrottled() {
        Duration interval = this.properties == null || this.properties.getStream() == null ? null
                : this.properties.getStream().getIndexPruneInterval();
        if (interval == null || interval.isZero() || interval.isNegative()) {
            return;
        }
        long now = System.currentTimeMillis();
        long last = this.indexPrunedAtMs.get();
        if (now - last >= interval.toMillis() && this.indexPrunedAtMs.compareAndSet(last, now)) {
            pruneRunIndex();
        }
    }

    // ── 挂起（硬规范①的落点） ──────────────────────────────────────────────

    /**
     * 硬规范①：把挂起中的 {@code assistant(tool_calls)} 与每个待决条目先写进 Redis，
     * 然后调用方才能进入阻塞等待。写失败必须抛出去 —— 宁可不挂起（回落官方执行），
     * 也不能出现"阻塞住了但 Redis 里没有状态"。
     */
    public void saveSuspended(String runId, String assistantContent, List<PendingToolCall> pendings,
                              List<Message> history, MessageJsonCodec codec) {
        saveSuspended(runId, assistantContent, null, pendings, history, codec, null);
    }

    /**
     * 硬规范①（推理元数据版）：把挂起中那条 assistant 的<b>完整 metadata</b> 一并外置。
     *
     * <p>为什么必须带上：续跑侧 {@code RecoveryCoordinator} 重建的是
     * {@code assistant(tool_calls)}，只存正文/tool_calls 会让 {@code reasoningContent} 之外的
     * 推理字段（{@code encrypted_content} / {@code signature} / {@code thinking} / 厂商私有键）
     * 在这一轮续跑时全部丢失 —— 只认一个键就把协议绑死在某个 provider 上。
     *
     * <p>结构<b>不透明</b>：整份 map 原样写 JSON、原样读回，<b>不解析、不截断、不筛选键</b>。
     *
     * @param assistantMetadata 上游 assistant 的 metadata（null = 没有；空 map 与 null 不混同）
     */
    public void saveSuspended(String runId, String assistantContent, List<PendingToolCall> pendings,
                              List<Message> history, MessageJsonCodec codec, Map<String, Object> assistantMetadata) {
        saveSuspended(runId, assistantContent, null, pendings, history, codec, assistantMetadata);
    }

    public void saveSuspended(String runId, String assistantContent, String fullText, List<PendingToolCall> pendings,
                              List<Message> history, MessageJsonCodec codec, Map<String, Object> assistantMetadata) {
        if (!isWritePermitted(runId, "suspended snapshot")) {
            throw new AiStateUnavailableException("Cannot confirm resume authority; refusing to write parked state " + runId);
        }
        RunSnapshot snapshot = get(runId);
        if (snapshot == null) {
            throw new IllegalStateException("Run snapshot not found before parking " + runId);
        }
        for (PendingToolCall pending : pendings) {
            // 只给真正挂起的条目打"请求时刻"：预检失败等已结算条目（非 PENDING）在挂起前就写了
            // requestedAtMs/resolvedAtMs，这里再覆写会造出 resolvedAtMs < requestedAtMs 的时间倒挂。
            if (!Objects.equals(PendingToolCall.PENDING, pending.getStatus())) {
                continue;
            }
            pending.setRequestedAtMs(System.currentTimeMillis());
            putPending(runId, pending);
        }
        CorrectionPrefixes.recordParkedFullText(snapshot, fullText);
        snapshot.setAssistantContent(assistantContent);
        snapshot.setAssistantMetadata(assistantMetadata == null ? null : new LinkedHashMap<>(assistantMetadata));
        snapshot.setInFlightToolCalls(pendings);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        save(snapshot);
    }

    /**
     * 挂起条目写口：claim 从已注册执行上下文解析（{@link #resolveClaimToken}），Java 侧复核
     * run lease + 会话 claim 后，同槽 Lua 再用同一期望值校验一次，
     * {@code HSET + PEXPIRE} 与 claim 判定在同一原子步内完成。claim 失效时失败关闭。
     */
    public void putPending(String runId, PendingToolCall pending) {
        putPending(runId, pending, null);
    }

    /**
     * 显式 claim 的挂起条目写口：决策路径必须走这一口 —— claim 既做 Java 侧组合写门复核，
     * 也作为同槽 Lua 的 {@code CLAIM_GATE} 期望值，缺失或失配一律失败关闭。
     */
    public void putPending(String runId, PendingToolCall pending, ClaimToken claim) {
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (effectiveClaim != null && !isClaimWritePermitted(runId, effectiveClaim, "pending entry write")) {
            throw new AiStateUnavailableException("Cannot confirm conversation claim; refusing to write pending entry "
                    + pending.getToolCallId());
        }
        markRecoveryDueForStateWrite(runId);
        try {
            Long result = this.redis.execute(PENDING_PUT_CLAIM_SCRIPT,
                    List.of(pendingKey(runId), claimKeyForRun(runId)),
                    pending.getToolCallId(), AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending),
                    String.valueOf(ttlFor(runId).toMillis()), claimExpected(effectiveClaim));
            if (result == null || result != 1L) {
                throw new AiStateUnavailableException("Conversation claim lost; pending entry not written "
                        + pending.getToolCallId());
            }
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to write pending entry " + pending.getToolCallId(), ex);
        }
    }

    /**
     * 执行结果只允许由原 claim owner 在原 epoch 内回写。
     *
     * <p><b>组合写门</b>（B3d-d）：claim 从已注册执行上下文解析（{@link #resolveClaimToken} /
     * {@link #claimFor(String)}），Java 侧复核 run lease + 会话 claim，同槽 Lua 再用同一期望值
     * 走 {@code CLAIM_GATE}；认领证据（{@code <epoch>|<owner>}）、fence、待决状态与 TTL 的判定顺序不变。
     */
    public void completeExecution(String runId, PendingToolCall pending, long claimedEpoch, String claimedBy) {
        ClaimToken effectiveClaim = resolveClaimToken(runId, null);
        if (!isWritePermitted(runId, effectiveClaim, "tool execution settlement")) {
            throw new AiStateUnavailableException("Cannot confirm resume authority; refusing to settle execution result "
                    + pending.getToolCallId());
        }
        String expectedClaim = claimedEpoch + "|" + claimedBy;
        try {
            List<?> result = this.redis.execute(COMPLETE_EXECUTION_SCRIPT,
                    List.of(pendingKey(runId), claimKey(runId), fenceKey(runId), claimKeyForRun(runId)),
                    pending.getToolCallId(),
                    expectedClaim, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending), String.valueOf(ttlFor(runId).toMillis()),
                    String.valueOf(claimedEpoch), claimExpected(effectiveClaim));
            if (result == null || CollectionUtils.size(result) < 2 || ((Number) result.getFirst()).longValue() != 1L) {
                String outcome = result == null || CollectionUtils.size(result) < 2 ? "UNKNOWN" : String.valueOf(result.get(1));
                throw new AiStateUnavailableException("Execution write-back condition mismatch " + pending.getToolCallId() + ": " + outcome);
            }
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to conditionally write execution result " + pending.getToolCallId(), ex);
        }
    }

    public List<PendingToolCall> pendings(String runId) {
        return readPendings(runId, false);
    }

    /**
     * <b>非抛</b>整批读口（展示 / 诊断 / 取消收尾）：决策 guard 读不出来时返回<b>未合并 guard 的
     * 原始条目</b>并计数，而不是让调用方整页 500 或缺条目。
     *
     * <p>为什么需要它：A6 的 fail-closed 只应作用于"回灌/决策"这类会改变状态的读；列表、诊断、
     * 取消收尾若也抛，Redis 一次抖动就会让"取消"卡在中间（条目仍 PENDING）或让运维在最需要
     * 诊断时看不到任何东西。调用方必须把本方法的结果视为<b>可能未收敛</b>的视图。
     */
    public List<PendingToolCall> pendingsLenient(String runId) {
        return readPendings(runId, true);
    }

    private List<PendingToolCall> readPendings(String runId, boolean lenient) {
        List<Map<Object, Object>> batch = readPendingHashes(runId);
        if (batch != null) {
            return decodePendings(batch.getFirst(), batch.get(1), batch.get(2));
        }
        return readPendingsSeparately(runId, lenient);
    }

    private List<PendingToolCall> readPendingsSeparately(String runId, boolean lenient) {
        Map<Object, Object> all;
        try {
            all = this.redis.opsForHash().entries(pendingKey(runId));
        } catch (Exception ex) {
            if (!lenient) {
                throw new AiStateUnavailableException("Failed to read pending entry batch: " + runId, ex);
            }
            RedisDegradation.record(RedisDegradation.A6_PENDING_READ, ex);
            log.warn("pending entries read failed runId={} (lenient reader degrades to empty; cancel finalize/display continue)", runId, ex);
            return List.of();
        }
        Map<Object, Object> markers = requestMarkers(runId);
        Map<Object, Object> decisions = lenient ? decisionMarkersLenient(runId) : decisionMarkers(runId);
        return decodePendings(all, markers, decisions);
    }

    private List<Map<Object, Object>> readPendingHashes(String runId) {
        List<String> keys = List.of(pendingKey(runId), reqKey(runId), decidedKey(runId));
        try {
            List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
                for (String key : keys) {
                    connection.hashCommands().hGetAll(key.getBytes(StandardCharsets.UTF_8));
                }
                return null;
            });
            if (results == null || CollectionUtils.size(results) < CollectionUtils.size(keys)) {
                return null;
            }
            List<Map<Object, Object>> out = new ArrayList<>(CollectionUtils.size(keys));
            for (int index = 0; index < CollectionUtils.size(keys); index++) {
                if (!(results.get(index) instanceof Map<?, ?> entries)) {
                    return null;
                }
                Map<Object, Object> normalized = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : entries.entrySet()) {
                    normalized.put(asString(entry.getKey()), asString(entry.getValue()));
                }
                out.add(normalized);
            }
            return out;
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("pipelined-pending-marker-read")) {
                log.warn("pipelined pending/marker read failed runId={} (using separate reads)", runId, ex);
            }
            return null;
        }
    }

    private List<PendingToolCall> decodePendings(Map<Object, Object> all, Map<Object, Object> markers,
                                                 Map<Object, Object> decisions) {
        List<PendingToolCall> out = new ArrayList<>();
        for (Map.Entry<Object, Object> entry : all.entrySet()) {
            try {
                PendingToolCall pending = AiJsonUtils.OBJECT_MAPPER.readValue(String.valueOf(entry.getValue()),
                        PendingToolCall.class);
                applyRequestMarker(pending, markers.get(entry.getKey()));
                applyDecisionMarker(pending, decisions.get(entry.getKey()));
                out.add(pending);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to read pending entry: " + entry.getValue(), ex);
            }
        }
        return out;
    }

    public PendingToolCall pending(String runId, String toolCallId) {
        PendingToolCall pending = pendingRaw(runId, toolCallId);
        if (pending == null) {
            return null;
        }
        applyRequestMarker(pending, requestMarker(runId, toolCallId));
        // I2①：WAL 的读侧收敛（另一次往返）。单条读多一次 HGET 是刻意的 —— 这里回答的是
        // "这张卡现在到底算不算已决"，判错的代价是"已决的卡又被当成待人工输入"。
        applyDecisionMarker(pending, decisionMarker(runId, toolCallId));
        return pending;
    }

    /**
     * <b>非抛</b>单条读口（确认门等待循环 / 诊断 / 取消收尾）：guard 读不出来时返回原始条目，
     * 不把一次 Redis 抖动升级成等待线程退出。需要强一致判定的路径（回灌/决策）仍用 {@link #pending}。
     */
    public PendingToolCall pendingLenient(String runId, String toolCallId) {
        PendingToolCall pending;
        try {
            pending = pendingRaw(runId, toolCallId);
        } catch (RuntimeException ex) {
            RedisDegradation.record(RedisDegradation.A6_PENDING_READ, ex);
            log.warn("pending entry read failed runId={} toolCallId={} (lenient reader degrades to null)", runId, toolCallId, ex);
            return null;
        }
        if (pending == null) {
            return null;
        }
        applyRequestMarker(pending, requestMarker(runId, toolCallId));
        applyDecisionMarker(pending, decisionMarkerLenient(runId, toolCallId));
        return pending;
    }

    /**
     * 未做任何读侧合并的<b>原始</b>条目（诊断 / WAL 补齐用）。
     *
     * <p>为什么需要它：{@link #pending} 会把 req 位与 guard 结论合进返回值（读侧收敛），
     * 而 WAL 补齐要判断的是"<b>存储里</b>还是不是 PENDING"—— 用合并后的视图去判断，
     * 永远看不到"该补"的那一态。
     *
     * @return 条目原样；不存在返回 null
     */
    public PendingToolCall pendingRaw(String runId, String toolCallId) {
        String raw;
        try {
            raw = (String) this.redis.opsForHash().get(pendingKey(runId), toolCallId);
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A6_PENDING_READ, ex);
            throw new AiStateUnavailableException("Failed to read pending entry " + toolCallId, ex);
        }
        if (raw == null) {
            return null;
        }
        try {
            return AiJsonUtils.OBJECT_MAPPER.readValue(raw, PendingToolCall.class);
        } catch (Exception ex) {
            // JSON 损坏是数据错误，不是基础设施故障：保持原 IllegalStateException。
            throw new IllegalStateException("Failed to read pending entry " + toolCallId, ex);
        }
    }

    /**
     * 单条目的 guard 值（null = 未决；读失败 <b>抛</b>，不得折成"未决策"）。
     *
     * <p><b>A6 fail-closed</b>：guard 读失败若按 null 处理，已决的卡会被当成"待人工输入"重新挂起
     * （用户被重复问、审批语义漂移）。读成功且无该 field 才是真正的"未决策"。
     */
    private Object decisionMarker(String runId, String toolCallId) {
        try {
            return this.redis.opsForHash().get(decidedKey(runId), toolCallId);
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A6_DECISION_GUARD_READ, ex);
            log.warn("decision guard read failed runId={} toolCallId={} (read side fail-closed: refusing to rebuild the card as undecided)",
                    runId, toolCallId, ex);
            throw new AiStateUnavailableException("Failed to read decision guard " + toolCallId, ex);
        }
    }

    /**
     * 非抛版单条 guard 读口（展示/等待循环/取消收尾）：读失败计为降级并返回 null。
     */
    private Object decisionMarkerLenient(String runId, String toolCallId) {
        try {
            return this.redis.opsForHash().get(decidedKey(runId), toolCallId);
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A6_DECISION_GUARD_READ, ex);
            if (LogSampling.canAcquire("decision-guard-read-lenient")) {
                log.warn("decision guard read failed runId={} toolCallId={} (lenient reader continues with unmerged guard)",
                        runId, toolCallId, ex);
            }
            return null;
        }
    }

    /**
     * 整批 guard 值（{@link #pendings} 一次读完，避免 N 次往返；读失败抛，不得折成空表）。
     */
    private Map<Object, Object> decisionMarkers(String runId) {
        try {
            Map<Object, Object> markers = this.redis.opsForHash().entries(decidedKey(runId));
            return ObjectUtils.getIfNull(markers, Map.of());
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A6_DECISION_GUARD_READ, ex);
            log.warn("decision guard read failed runId={} (batch read side fail-closed: refusing to rebuild the card as undecided)", runId, ex);
            throw new AiStateUnavailableException("Failed to read decision guard batch " + runId, ex);
        }
    }

    /**
     * 非抛版整批 guard 读口（展示/取消收尾）：读失败返回空表并计数。
     */
    private Map<Object, Object> decisionMarkersLenient(String runId) {
        try {
            Map<Object, Object> markers = this.redis.opsForHash().entries(decidedKey(runId));
            return ObjectUtils.getIfNull(markers, Map.of());
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A6_DECISION_GUARD_READ, ex);
            if (LogSampling.canAcquire("decision-guard-batch-read-lenient")) {
                log.warn("decision guard read failed runId={} (lenient reader continues with unmerged guard)", runId, ex);
            }
            return Map.of();
        }
    }

    /**
     * 把 guard 里的结论合到读出的条目上（I2①：WAL 的<b>读侧</b>收敛，只读不写）。
     *
     * <p>与 {@link #applyRequestMarker} 同一手法（grant-only）：条目说 PENDING、guard 说已决 ⇒
     * 以 guard 为准 —— 这正是"决策已落、条目未跟"（上一写者死在两步之间）的收敛点。
     *
     * <h2>为什么只合并"可重建"的三种结论（I1）</h2>
     * {@link PendingToolCall#REJECTED} / {@link PendingToolCall#FRONTEND_CANCELLED} / {@code CANCELLED}
     * 的语义是<b>纯终态</b>：结论本身就是全部信息，不需要载荷，读侧据 guard 就能完整重建。
     * {@link PendingToolCall#FRONTEND_RESULT} 不行 —— 它必须带 {@code resultText}（用户填的值），
     * 裸状态会让卡"已决但没有结果"；{@link PendingToolCall#APPROVED} 同理不合并（放行的含义是
     * "可以执行"，条目仍需保留 {@code executed=false} 等执行侧字段，由驱动方按 E2 语义补）。
     * 所以这两类在 guard 有值、条目仍 PENDING 时<b>保持 PENDING</b>（宁可让卡继续显示为待处理，
     * 也不让用户看到一张没有内容的已决卡）。
     */
    private static void applyDecisionMarker(PendingToolCall pending, Object guardValue) {
        if (pending == null || guardValue == null || !Objects.equals(PendingToolCall.PENDING, pending.getStatus())) {
            return;
        }
        String raw = String.valueOf(guardValue);
        int sep = Strings.CS.indexOf(raw, "|");
        String status = StringUtils.substringBefore(raw, "|");
        if (!isDecisionStatusMergeable(status)) {
            return;
        }
        pending.setStatus(status);
        pending.setExecuted(false);
        if (Objects.equals(PendingToolCall.REJECTED, status)) {
            pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.REJECTED.wire());
            pending.setCode(null);
            if (pending.getResultText() == null) {
                pending.setResultText("用户拒绝了该操作，工具未执行。");
            }
        } else if (Objects.equals(PendingToolCall.FRONTEND_CANCELLED, status)) {
            pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.CANCELLED.wire());
            pending.setCode(com.example.configmgr.ai.tool.ToolOutcome.CODE_FRONTEND_CANCELLED);
        } else if (Objects.equals(PendingToolCall.CANCELLED, status)) {
            pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.CANCELLED.wire());
            pending.setCode(com.example.configmgr.ai.tool.ToolOutcome.CODE_RUN_CANCELLED);
        }
        // 结算时刻取 guard 里记的 atMs（有的话）：它是"决策真正发生的时刻"，比读侧此刻更准。
        // 值形可以是 status|atMs|instanceId、status|atMs 或裸 status —— 有第二个 | 取中间段，
        // 否则取余段；空值或非数字只缺时间，不影响已成立的状态。
        if (sep >= 0) {
            int end = Strings.CS.indexOf(raw, "|", sep + 1);
            String atMsText = end < 0 ? StringUtils.substring(raw, sep + 1)
                    : StringUtils.substring(raw, sep + 1, end);
            long atMs = NumberUtils.toLong(atMsText, -1L);
            if (atMs > 0L) {
                pending.setResolvedAtMs(atMs);
            }
        }
    }

    /**
     * 读侧可据 guard 完整重建的结论集合（I1；见 {@link #applyDecisionMarker}）。
     */
    public static boolean isDecisionStatusMergeable(String status) {
        return Objects.equals(PendingToolCall.REJECTED, status)
                || Objects.equals(PendingToolCall.FRONTEND_CANCELLED, status)
                || Objects.equals(PendingToolCall.CANCELLED, status);
    }

    public static boolean mergeableDecisionStatus(String status) {
        return isDecisionStatusMergeable(status);
    }

    /**
     * 单个条目的 req 位（{@code ai:req:} 的 field；null = 未置位/未发射）。
     */
    private Object requestMarker(String runId, String toolCallId) {
        try {
            return this.redis.opsForHash().get(reqKey(runId), toolCallId);
        } catch (Exception ex) {
            // 位读不出来不影响条目本身（宁可按"未发射"处理：少一张卡，不让用户点到未生效的卡）
            if (LogSampling.canAcquire("request-frame-marker-read")) {
                log.warn("request frame marker read failed runId={} toolCallId={}", runId, toolCallId, ex);
            }
            return null;
        }
    }

    /**
     * 整批 req 位（{@link #pendings} 一次读完，避免 N 次往返）。
     */
    private Map<Object, Object> requestMarkers(String runId) {
        try {
            Map<Object, Object> markers = this.redis.opsForHash().entries(reqKey(runId));
            return ObjectUtils.getIfNull(markers, Map.of());
        } catch (Exception ex) {
            if (LogSampling.canAcquire("request-frame-markers-read")) {
                log.warn("request frame marker read failed runId={}", runId, ex);
            }
            return Map.of();
        }
    }

    /**
     * 把独立 HASH 里的 req 位合到读出的条目上（B23L1 批②a / 方案第 5 条）。
     *
     * <p>只<b>授予</b>不<b>清除</b>：HASH 里没有该 field 时保持条目 JSON 自带的 {@code req}
     * （该位随条目一起落库的形态），有则以 HASH 为准（首写者的时刻）。
     */
    private static void applyRequestMarker(PendingToolCall pending, Object marker) {
        if (pending == null || marker == null) {
            return;
        }
        pending.setReq(Boolean.TRUE);
        long atMs = NumberUtils.toLong(String.valueOf(marker), -1L);
        if (atMs > 0L) {
            pending.setReqAtMs(atMs);
        }
    }

    /**
     * L0：给待决条目置「请求帧已发」位（{@link PendingToolCall#getReq()}）。
     *
     * <p>时机 = {@code ConfirmGate#await} <b>发射请求帧之前</b>（先置位、后发帧）：反过来先发帧再置位，
     * "帧已到、位未落"的窗口里刷新会拿不到这张卡；先置位最坏只是"位已落、帧紧跟着发出"，
     * 刷新重建出的卡与随后到达的帧同形，无副作用。
     *
     * <h2>位搬到独立 HASH（{@code ai:req:<runId>}，HSETNX）</h2>
     * "读整条 JSON → 改 req → 整条写回"与并发落库的决策是<b>互相覆盖</b>关系：
     * 读时 {@code PENDING}、写前他方落了 {@code APPROVED}，回写的旧副本会把决策覆盖回
     * {@code PENDING}（M-2：请求帧还在发、决策却丢了，条目重新变成"待人工输入"）。
     * 拆成 HSETNX 之后：<b>首写者胜</b>（重复置位不改首次时刻），置位路径<b>不再触碰条目</b>
     * ⇒ 决策永不丢、取消不会被复活。
     *
     * <p>写后重读一次再返回：调用方（{@code ConfirmGate#reserveRequestSlot} 的 M-1 复判）要据
     * 返回值的 {@code resolved()} 判断"读与写之间是否已被决"，返回陈旧副本就复判不出来。
     *
     * <p><b>代价 = 3 次往返</b>（读条目 → {@code HSETNX} + {@code EXPIRE} → 读回），换的是"置位永不
     * 覆盖并发决策"的一致性：这条路径每张卡只走一次（请求帧发射前），不是热路径；用一次
     * {@code WATCH/MULTI} 或 Lua 省掉读回也可以，但会把"条目不回写"这条不变量埋进脚本里，
     * 排障时看不见（L0 修复的正是"回写把决策覆盖回 PENDING"）。
     *
     * @param atMs 置位时刻（调用方单点取钟，便于与帧内时间对账）
     * @return 置位后的条目（已并入 req 位）；条目不存在返回 null
     */
    public PendingToolCall markRequestEmitted(String runId, String toolCallId, long atMs) {
        PendingToolCall pending;
        try {
            pending = pending(runId, toolCallId);
        } catch (AiStateUnavailableException ex) {
            log.warn("request frame entry read failed runId={} toolCallId={} "
                    + "(degrading to unknown, not blocking this turn)", runId, toolCallId, ex);
            pending = pendingLenient(runId, toolCallId);
        }
        if (pending == null || !Objects.equals(PendingToolCall.PENDING, pending.getStatus())) {
            return pending;
        }
        try {
            this.redis.opsForHash().putIfAbsent(reqKey(runId), toolCallId, String.valueOf(atMs));
            this.redis.expire(reqKey(runId), ttlFor(runId));
        } catch (Exception ex) {
            // 位没落不影响本次请求帧发射（刷新恢复会少一张卡，但不阻断本轮）
            log.warn("request frame marker write failed runId={} toolCallId={} (frame still emitted)", runId, toolCallId, ex);
        }
        try {
            PendingToolCall fresh = pending(runId, toolCallId);
            return ObjectUtils.getIfNull(fresh, pending);
        } catch (AiStateUnavailableException ex) {
            log.warn("post-set request frame recheck failed runId={} toolCallId={} "
                    + "(keeping known entry, not blocking this turn)", runId, toolCallId, ex);
            return pending;
        }
    }

    // ── 执行认领 / 台账（跨进程不重放） ────────────────────────────────────

    /**
     * 原子认领一次真实执行（SP-02 E2 语义的补强）。
     *
     * <p>
     * 同槽 Lua 保证同一个 {@code toolCallId} 全集群只可能有一个实例认领成功，
     * 且认领发生在<b>执行之前</b>。认领成功即把 {@code claimedAtMs / executed=true / executedBy}
     * 写进待决条目 —— 于是"放行后进程死亡 → 新实例续跑"这一窗口里，新实例只会看到
     * {@code APPROVED + executed=false}（此时可安全补执行），而"已在执行中"的状态
     * 永远不会被第二个实例当作"未执行"再执行一次。
     *
     * <p>
     * <b>N5</b>：时间戳分列 —— {@code claimedAtMs} = 认领时刻（执行<b>前</b>），
     * {@code executedAtMs} = 执行完成时刻（由调用方在执行返回后写），两者不再互相覆写。
     *
     * <p>
     * <b>B23L1 批②a</b>：值形为 {@code <epoch>|<instanceId>}（认领能与续跑权对账），
     * 原子排他语义不变；读口 {@link #claimedBy} 剥前缀，对调用方返回的仍是实例标识。
     * 认领所用 epoch 同时写进条目的 {@link PendingToolCall#getClaimedEpoch()}。
     *
     * @return true = 本次由当前实例认领（可以执行）；false = 已被他实例认领或本实例已失去续跑权
     * （<b>不得</b>执行）。批③a 起两者可用 {@link #tryClaimExecution} 区分（{@code LOST} /
     * {@code STALE_FENCE}）
     */
    public boolean isExecutionClaimed(String runId, String toolCallId, String executedBy) {
        // 批③a：布尔口保留（既有调用与用例零改动），三态由 tryClaimExecution 给出；
        // LOST 与 STALE_FENCE 在布尔面上都是 false（"不得执行"这一点相同）。
        return tryClaimExecution(runId, toolCallId, executedBy).isWon();
    }

    public boolean claimExecution(String runId, String toolCallId, String executedBy) {
        return isExecutionClaimed(runId, toolCallId, executedBy);
    }

    /**
     * 原子认领并给出结论。与 {@link #claimExecution} 共用同一段 Lua：取消事实、fence、原状态、
     * claim 和完整 pending 一次推进；取消命中时不写新 claim，见 {@link ClaimOutcome#CANCELLED}。
     */
    public ClaimResult tryClaimExecution(String runId, String toolCallId, String executedBy) {
        return tryClaimExecution(runId, toolCallId, executedBy, null);
    }

    /**
     * 组合写门认领：会话 claim 校验与 fence/取消/pending 在同一脚本内完成。
     */
    public ClaimResult tryClaimExecution(String runId, String toolCallId, String executedBy, ClaimToken claim) {
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (effectiveClaim != null && !isClaimWritePermitted(runId, effectiveClaim, "new tool claim")) {
            return new ClaimResult(ClaimOutcome.STALE_FENCE, heldRunEpoch(runId), 0L);
        }
        LeaseService.LeaseAuthority authority = runLeaseAuthority(runId);
        if (authority.isReadOnly()) {
            warnReadOnly(runId, authority, "new tool claim");
            return new ClaimResult(ClaimOutcome.STALE_FENCE, heldRunEpoch(runId), 0L);
        }
        long epoch = heldRunEpoch(runId);
        List<?> result = this.redis.execute(CLAIM_EXECUTION_SCRIPT,
                List.of(claimKey(runId), pendingKey(runId), fenceKey(runId), CancellationRegistry.cancelKey(runId),
                        claimKeyForRun(runId)),
                toolCallId, String.valueOf(epoch), executedBy, String.valueOf(System.currentTimeMillis()),
                String.valueOf(ttlFor(runId).toMillis()), claimExpected(effectiveClaim));
        if (result == null || CollectionUtils.size(result) < 3) {
            throw new AiStateUnavailableException("Claim script returned null " + toolCallId);
        }
        long fence = ((Number) result.get(2)).longValue();
        String outcome = String.valueOf(result.get(1));
        if (Objects.equals("CLAIM_LOST", outcome)) {
            log.warn("CLAIM_LOST refused claim runId={} toolCallId={} fence={}", runId, toolCallId, fence);
            return new ClaimResult(ClaimOutcome.STALE_FENCE, epoch, fence);
        }
        if (Objects.equals("CANCELLED", outcome)) {
            return new ClaimResult(ClaimOutcome.CANCELLED, epoch, fence);
        }
        if (Objects.equals("STALE_EPOCH", outcome)) {
            log.warn("STALE_EPOCH refused claim runId={} toolCallId={} epoch={} fence={}", runId, toolCallId,
                    epoch, fence);
            return new ClaimResult(ClaimOutcome.STALE_FENCE, epoch, fence);
        }
        boolean won = ((Number) result.getFirst()).longValue() == 1L && Objects.equals("WON", outcome);
        return new ClaimResult(won ? ClaimOutcome.WON : ClaimOutcome.LOST, epoch, fence);
    }

    /**
     * continuation 认领结论：只有 {@link ContinuationClaimOutcome#WON} 允许本次驱动。
     */
    public enum ContinuationClaimOutcome {
        WON, ALREADY_CLAIMED, CONSUMED, STARTED, STALE, UNAVAILABLE
    }

    public record ContinuationClaim(ContinuationClaimOutcome outcome, String detail) {

        public boolean isWon() {
            return this.outcome == ContinuationClaimOutcome.WON;
        }
    }

    /**
     * started 门结论：只有 {@link ContinuationStartOutcome#STARTED} 允许进入驱动。
     */
    public enum ContinuationStartOutcome {
        STARTED, STARTED_BY_OTHER, CONSUMED_BY_OTHER, NOT_OWNER, UNAVAILABLE
    }

    public record ContinuationStart(ContinuationStartOutcome outcome, String detail) {

        public boolean isStarted() {
            return this.outcome == ContinuationStartOutcome.STARTED;
        }
    }

    /**
     * driven 门结论：只有 {@link ContinuationDrivenOutcome#DRIVEN} 允许继续写 consumed。
     */
    public enum ContinuationDrivenOutcome {
        DRIVEN, NOT_STARTED, NOT_OWNER, DRIVEN_BY_OTHER, CONSUMED, NOT_CONSUMABLE, UNAVAILABLE
    }

    public record ContinuationDriven(ContinuationDrivenOutcome outcome, String detail) {

        public boolean isDriven() {
            return this.outcome == ContinuationDrivenOutcome.DRIVEN;
        }
    }

    /**
     * 前端结局/超时的跨实例唯一 continuation 认领：只接受 FRONTEND_RESULT/FRONTEND_CANCELLED/TIMEOUT，
     * 且 continuationId 为空或已超过 {@link #CONTINUATION_STALE_MS}；同槽 Lua 写认领并续期。
     * 禁止以普通 SET 兜底 —— 读/脚本失败一律 {@link ContinuationClaimOutcome#UNAVAILABLE}。
     */
    public ContinuationClaim claimContinuation(String runId, String toolCallId, String dispatchId, long nowMs,
                                               ClaimToken claim) {
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (effectiveClaim != null && !isClaimWritePermitted(runId, effectiveClaim, "continuation claim")) {
            log.warn("continuation claim rejected: session claim lost runId={} toolCallId={} dispatchId={}",
                    runId, toolCallId, dispatchId);
            return new ContinuationClaim(ContinuationClaimOutcome.STALE, "CLAIM_LOST");
        }
        String expected = claimExpected(effectiveClaim);
        List<?> result;
        try {
            result = this.redis.execute(CLAIM_CONTINUATION_SCRIPT,
                    List.of(pendingKey(runId), claimKeyForRun(runId)),
                    toolCallId, dispatchId, String.valueOf(nowMs), String.valueOf(ttlFor(runId).toMillis()),
                    String.valueOf(CONTINUATION_STALE_MS), expected);
        } catch (RuntimeException ex) {
            log.warn("continuation claim failed runId={} toolCallId={} dispatchId={}", runId, toolCallId,
                    dispatchId, ex);
            return new ContinuationClaim(ContinuationClaimOutcome.UNAVAILABLE, "SCRIPT_ERROR");
        }
        if (result == null || CollectionUtils.size(result) < 2) {
            log.warn("continuation claim returned null runId={} toolCallId={} dispatchId={}", runId, toolCallId,
                    dispatchId);
            return new ContinuationClaim(ContinuationClaimOutcome.UNAVAILABLE, "NULL_RESULT");
        }
        String code = String.valueOf(result.get(1));
        if (((Number) result.get(0)).longValue() == 1L && Objects.equals("WON", code)) {
            return new ContinuationClaim(ContinuationClaimOutcome.WON, code);
        }
        return switch (code) {
            case "ALREADY_CLAIMED" -> new ContinuationClaim(ContinuationClaimOutcome.ALREADY_CLAIMED, code);
            case "CONSUMED" -> new ContinuationClaim(ContinuationClaimOutcome.CONSUMED, code);
            case "STARTED" -> new ContinuationClaim(ContinuationClaimOutcome.STARTED, code);
            case "CLAIM_LOST" -> new ContinuationClaim(ContinuationClaimOutcome.STALE, code);
            default -> new ContinuationClaim(ContinuationClaimOutcome.UNAVAILABLE, code);
        };
    }

    /**
     * 一次性 drive started 门（同一 pending HASH 整批原子）：只允许本 dispatch 已赢得的条目；
     * 任一条缺失/损坏/非可消费状态/已他人 started/已他人 consumed/认领不属于本 dispatch，
     * 或 started/driven 数据异常，则整批不写。同 dispatch 重复写幂等；门失败时调用方不得进入模型。
     */
    public ContinuationStart startContinuation(String runId, List<String> toolCallIds, String dispatchId,
                                               long nowMs, ClaimToken claim) {
        if (CollectionUtils.isEmpty(toolCallIds)) {
            return new ContinuationStart(ContinuationStartOutcome.STARTED, "EMPTY");
        }
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (effectiveClaim != null && !isClaimWritePermitted(runId, effectiveClaim, "continuation start")) {
            log.warn("continuation start rejected: session claim lost runId={} dispatchId={}", runId, dispatchId);
            return new ContinuationStart(ContinuationStartOutcome.UNAVAILABLE, "CLAIM_LOST");
        }
        List<Object> args = new ArrayList<>();
        args.add(dispatchId);
        args.add(String.valueOf(nowMs));
        args.add(String.valueOf(ttlFor(runId).toMillis()));
        args.add(claimExpected(effectiveClaim));
        args.addAll(toolCallIds);
        List<?> result;
        try {
            result = this.redis.execute(START_CONTINUATION_SCRIPT,
                    List.of(pendingKey(runId), claimKeyForRun(runId)), args.toArray());
        } catch (RuntimeException ex) {
            log.warn("continuation start failed runId={} dispatchId={}", runId, dispatchId, ex);
            return new ContinuationStart(ContinuationStartOutcome.UNAVAILABLE, "SCRIPT_ERROR");
        }
        if (result == null || CollectionUtils.size(result) < 2) {
            log.warn("continuation start returned null runId={} dispatchId={}", runId, dispatchId);
            return new ContinuationStart(ContinuationStartOutcome.UNAVAILABLE, "NULL_RESULT");
        }
        String code = String.valueOf(result.get(1));
        if (((Number) result.get(0)).longValue() == 1L && Objects.equals("STARTED", code)) {
            return new ContinuationStart(ContinuationStartOutcome.STARTED, code);
        }
        return switch (code) {
            case "STARTED_BY_OTHER" -> new ContinuationStart(ContinuationStartOutcome.STARTED_BY_OTHER, code);
            case "CONSUMED_BY_OTHER" -> new ContinuationStart(ContinuationStartOutcome.CONSUMED_BY_OTHER, code);
            case "NOT_OWNER" -> new ContinuationStart(ContinuationStartOutcome.NOT_OWNER, code);
            default -> new ContinuationStart(ContinuationStartOutcome.UNAVAILABLE, code);
        };
    }

    /**
     * 真实 drive 已返回 CONTINUED/PARKED 后写 driven 事实（同一 pending HASH 整批原子）：
     * 任一条缺失/损坏/非可消费状态/已 consumed/未 started/started 异主/driven 异主则整批不写；
     * 同 dispatch 重复写幂等；门失败时调用方不得写 consumed 或报告成功。
     */
    public ContinuationDriven markContinuationDriven(String runId, List<String> toolCallIds, String dispatchId,
                                                     long nowMs, ClaimToken claim) {
        if (CollectionUtils.isEmpty(toolCallIds)) {
            return new ContinuationDriven(ContinuationDrivenOutcome.DRIVEN, "EMPTY");
        }
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (effectiveClaim != null && !isClaimWritePermitted(runId, effectiveClaim, "continuation driven")) {
            log.warn("continuation driven rejected: session claim lost runId={} dispatchId={}", runId, dispatchId);
            return new ContinuationDriven(ContinuationDrivenOutcome.UNAVAILABLE, "CLAIM_LOST");
        }
        List<Object> args = new ArrayList<>();
        args.add(dispatchId);
        args.add(String.valueOf(nowMs));
        args.add(String.valueOf(ttlFor(runId).toMillis()));
        args.add(claimExpected(effectiveClaim));
        args.addAll(toolCallIds);
        List<?> result;
        try {
            result = this.redis.execute(MARK_CONTINUATION_DRIVEN_SCRIPT,
                    List.of(pendingKey(runId), claimKeyForRun(runId)), args.toArray());
        } catch (RuntimeException ex) {
            log.warn("continuation driven failed runId={} dispatchId={}", runId, dispatchId, ex);
            return new ContinuationDriven(ContinuationDrivenOutcome.UNAVAILABLE, "SCRIPT_ERROR");
        }
        if (result == null || CollectionUtils.size(result) < 2) {
            log.warn("continuation driven returned null runId={} dispatchId={}", runId, dispatchId);
            return new ContinuationDriven(ContinuationDrivenOutcome.UNAVAILABLE, "NULL_RESULT");
        }
        String code = String.valueOf(result.get(1));
        if (((Number) result.get(0)).longValue() == 1L && Objects.equals("DRIVEN", code)) {
            return new ContinuationDriven(ContinuationDrivenOutcome.DRIVEN, code);
        }
        return switch (code) {
            case "NOT_STARTED" -> new ContinuationDriven(ContinuationDrivenOutcome.NOT_STARTED, code);
            case "NOT_OWNER" -> new ContinuationDriven(ContinuationDrivenOutcome.NOT_OWNER, code);
            case "DRIVEN_BY_OTHER" -> new ContinuationDriven(ContinuationDrivenOutcome.DRIVEN_BY_OTHER, code);
            case "CONSUMED" -> new ContinuationDriven(ContinuationDrivenOutcome.CONSUMED, code);
            case "NOT_CONSUMABLE" -> new ContinuationDriven(ContinuationDrivenOutcome.NOT_CONSUMABLE, code);
            default -> new ContinuationDriven(ContinuationDrivenOutcome.UNAVAILABLE, code);
        };
    }

    /**
     * 释放 continuation 认领：同槽 Lua 只在持久化 continuationId 等于本 dispatchId 且尚未 started/driven 时清除。
     */
    public boolean releaseContinuation(String runId, String toolCallId, String dispatchId) {
        try {
            List<?> result = this.redis.execute(RELEASE_CONTINUATION_SCRIPT, List.of(pendingKey(runId)),
                    toolCallId, dispatchId, String.valueOf(ttlFor(runId).toMillis()));
            return CollectionUtils.isNotEmpty(result) && ((Number) result.get(0)).longValue() == 1L;
        } catch (RuntimeException ex) {
            log.warn("continuation release failed runId={} toolCallId={} dispatchId={}", runId, toolCallId,
                    dispatchId, ex);
            return false;
        }
    }

    /**
     * 按 dispatchId 原子写“已消费”事实：要求 started == driven == dispatch 且未消费；
     * consumed 永久于该 pending 生命周期，不随 stale 重新可认领。
     * 释放认领不清除该事实；已由他人消费时拒绝覆盖。
     */
    public boolean consumeContinuation(String runId, String toolCallId, String dispatchId, long nowMs) {
        try {
            List<?> result = this.redis.execute(CONSUME_CONTINUATION_SCRIPT, List.of(pendingKey(runId)),
                    toolCallId, dispatchId, String.valueOf(nowMs), String.valueOf(ttlFor(runId).toMillis()));
            return CollectionUtils.isNotEmpty(result) && ((Number) result.get(0)).longValue() == 1L;
        } catch (RuntimeException ex) {
            log.warn("continuation consume failed runId={} toolCallId={} dispatchId={}", runId, toolCallId,
                    dispatchId, ex);
            return false;
        }
    }

    /**
     * 前端执行令牌换发结果（{@code minted=false} 时 {@code outcome} 说明跳过原因）。
     */
    public record FrontendTokenMint(boolean minted, String outcome, long snapshotVersion) {
    }

    /**
     * 前端认领结论：{@code WON/LOST/STALE/CANCELLED} 与认领后的快照版本。
     */
    public record FrontendClaim(String outcome, long epoch, long fence, long snapshotVersion) {

        public boolean isWon() {
            return Objects.equals("WON", this.outcome);
        }
    }

    /**
     * 给一条自动前端条目换发执行令牌（reissue 构建步骤；同槽原子）。
     *
     * <p>期望版本是<b>调用方读到的快照版本</b>：版本已变（别的 reissue 抢先）即 {@code STALE}，
     * 调用方必须放弃本批，避免两次 reissue 各自发出一张卡。逐条换发时把上一次返回的版本
     * 作为下一次的期望版本，于是整批换发只有一个写者。
     *
     * @param expectedVersion 期望快照版本；{@code <= 0} 表示不校验（尚无版本键）
     */
    public FrontendTokenMint mintFrontendExecutionToken(String runId, long runEpoch, String toolCallId, String token,
                                                        long expectedVersion) {
        String snapshotJson = readUiSnapshot(runId);
        Long uiver = readUiSnapshotVersion(runId);
        Long snapshotVersion = snapshotVersionOf(snapshotJson);
        requireConsistentVersions(uiver, snapshotVersion);
        Long authoritative = uiver != null ? uiver : snapshotVersion;
        if (expectedVersion > 0L && (authoritative == null || authoritative != expectedVersion)) {
            return new FrontendTokenMint(false, "STALE", authoritative == null ? 0L : authoritative);
        }
        long nextVersion = (authoritative == null ? 0L : authoritative) + 1L;
        String nextSnapshot = snapshotJson == null ? "" : snapshotWithVersion(snapshotJson, nextVersion);
        List<?> result = this.redis.execute(MINT_FRONTEND_TOKEN_SCRIPT,
                List.of(pendingKey(runId), uiSnapshotKey(runId), uiSnapshotVersionKey(runId),
                        CancellationRegistry.cancelKey(runId), fenceKey(runId), runKey(runId)),
                toolCallId, token, uiver == null ? "-" : String.valueOf(uiver), String.valueOf(nextVersion),
                String.valueOf(ttlFor(runId).toMillis()), String.valueOf(runEpoch), nextSnapshot);
        if (result == null || CollectionUtils.size(result) < 3) {
            throw new AiStateUnavailableException("Frontend token mint returned null " + toolCallId);
        }
        return new FrontendTokenMint(((Number) result.getFirst()).longValue() == 1L, String.valueOf(result.get(1)),
                ((Number) result.get(2)).longValue());
    }

    /**
     * 自动前端工具的执行认领（唯一胜者）。
     *
     * <p>身份、epoch、fence、取消、令牌与"未认领"判定，连同 pending 认领字段、快照 pending
     * 与 {@code snapshotVersion} 的推进都在同一段同槽脚本里完成；{@code coveredSeq} 不变。
     * 同令牌重复认领幂等返回 {@code WON}，异令牌 {@code LOST}，epoch 落后 {@code STALE}，
     * 取消事实 {@code CANCELLED}。
     */
    public FrontendClaim claimFrontendExecution(String runId, long runEpoch, String toolCallId, String claimantId,
                                                String token) {
        String snapshotJson = readUiSnapshot(runId);
        Long uiver = readUiSnapshotVersion(runId);
        Long snapshotVersion = snapshotVersionOf(snapshotJson);
        requireConsistentVersions(uiver, snapshotVersion);
        long baseVersion = uiver != null ? uiver : snapshotVersion == null ? 0L : snapshotVersion;
        long nowMs = System.currentTimeMillis();
        long nextVersion = baseVersion + 1L;
        String nextSnapshot = snapshotJson == null ? ""
                : snapshotWithClaim(snapshotJson, toolCallId, nextVersion, nowMs, runEpoch, this.instanceId,
                claimantId);
        List<?> result = this.redis.execute(CLAIM_FRONTEND_EXECUTION_SCRIPT,
                List.of(claimKey(runId), pendingKey(runId), fenceKey(runId), CancellationRegistry.cancelKey(runId),
                        runKey(runId), uiSnapshotKey(runId), uiSnapshotVersionKey(runId)),
                toolCallId, String.valueOf(runEpoch), claimantId, token, this.instanceId,
                String.valueOf(nowMs), String.valueOf(ttlFor(runId).toMillis()),
                uiver == null ? "-" : String.valueOf(uiver), String.valueOf(nextVersion), nextSnapshot);
        if (result == null || CollectionUtils.size(result) < 2) {
            throw new AiStateUnavailableException("Frontend claim script returned null " + toolCallId);
        }
        String reason = String.valueOf(result.get(1));
        long fence = CollectionUtils.size(result) > 2 ? ((Number) result.get(2)).longValue() : 0L;
        long version = CollectionUtils.size(result) > 3 ? ((Number) result.get(3)).longValue() : 0L;
        // 脚本内部把"输在哪里"编码成 LOST_*（排障用）；对外契约只有四态。
        String outcome = Strings.CS.startsWith(reason, "LOST") ? "LOST" : reason;
        if (log.isDebugEnabled()) {
            log.debug("frontend claim runId={} toolCallId={} epoch={} reason={} outcome={}", runId, toolCallId,
                    runEpoch, reason, outcome);
        }
        return new FrontendClaim(outcome, runEpoch, fence, version);
    }

    /**
     * 快照内声明的版本号（{@code null} = 无快照）；字段损坏直接失败关闭。
     */
    private static Long snapshotVersionOf(String snapshotJson) {
        if (StringUtils.isBlank(snapshotJson)) {
            return null;
        }
        try {
            JsonNode version = AiJsonUtils.OBJECT_MAPPER.readTree(snapshotJson).path("snapshotVersion");
            if (version.isNumber()) {
                return version.asLong();
            }
            return version.isTextual() ? Long.parseLong(version.asText()) : null;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("UI snapshot is unreadable", ex);
        }
    }

    /**
     * 版本键与快照内版本必须一致：不一致说明快照/版本不是同一次物化的产物，按不可用失败关闭。
     */
    private static void requireConsistentVersions(Long uiver, Long snapshotVersion) {
        if (uiver != null && snapshotVersion != null && uiver.longValue() != snapshotVersion.longValue()) {
            throw new AiStateUnavailableException("UI snapshot version disagrees with version key");
        }
    }

    /**
     * 用 Jackson 在原文档上改版本号：数组/对象保持原 JSON 类型（{@code []} 不会被写成 {@code {}}）。
     */
    private String snapshotWithVersion(String snapshotJson, long version) {
        ObjectNode snapshot = snapshotNode(snapshotJson);
        snapshot.put("snapshotVersion", String.valueOf(version));
        return writeSnapshotNode(snapshot);
    }

    /**
     * 用 Jackson 在快照的 pending 项上写认领字段，并推进版本；未命中条目不创建新项。
     */
    private String snapshotWithClaim(String snapshotJson, String toolCallId, long version, long nowMs, long epoch,
                                     String instanceId, String claimantId) {
        ObjectNode snapshot = snapshotNode(snapshotJson);
        JsonNode pending = snapshot.path("pending");
        if (pending.isArray()) {
            for (JsonNode node : pending) {
                if (node instanceof ObjectNode item && Objects.equals(toolCallId, item.path("toolCallId").asText())) {
                    item.put("claimedAtMs", String.valueOf(nowMs));
                    item.put("claimedEpoch", String.valueOf(epoch));
                    item.put("executedBy", instanceId);
                    item.put("claimantId", claimantId);
                }
            }
        }
        snapshot.put("snapshotVersion", String.valueOf(version));
        return writeSnapshotNode(snapshot);
    }

    private static ObjectNode snapshotNode(String snapshotJson) {
        try {
            JsonNode root = AiJsonUtils.OBJECT_MAPPER.readTree(snapshotJson);
            if (!(root instanceof ObjectNode snapshot)) {
                throw new AiStateUnavailableException("UI snapshot is not a JSON object");
            }
            return snapshot;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("UI snapshot is unreadable", ex);
        }
    }

    private static String writeSnapshotNode(ObjectNode snapshot) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
        } catch (Exception ex) {
            throw new AiStateUnavailableException("UI snapshot is not serializable", ex);
        }
    }

    /**
     * I-3 / Minor4：连接类失败可能被包装（RedisSystemException 等）——沿 cause 链判断。
     */
    private static boolean isConnectionFailure(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof DataAccessResourceFailureException || current instanceof QueryTimeoutException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    /**
     * 已落库的最大 epoch（{@code ai:fence:run:<runId>}；0 = <b>键不存在</b>或值 ≤ 0）。
     *
     * <p><b>A1 fail-closed</b>：读失败（Cluster 下 MOVED/TRYAGAIN、节点故障）<b>不再</b>折成
     * {@code 0} 放行认领 —— "读不出来"不等于"没有 fence"。认领路径会因此拒绝执行（宁可这一拍
     * 不执行，也不在 fencing 失效时重复执行副作用）；调用方看到的是明确的写入/读取失败，
     * 不是"什么都没发生"。
     *
     * @throws IllegalStateException fence 读不出来（连接异常 / 坏值）
     */
    public long fenceEpoch(String runId) {
        try {
            String raw = this.redis.opsForValue().get(fenceKey(runId));
            return Long.parseLong(ObjectUtils.getIfNull(raw, "0"));
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A1_FENCE_READ, ex);
            log.warn("fence read failed runId={} (claim side fail-closed: refusing claim, no fence=0 pass)", runId, ex);
            throw new AiStateUnavailableException("Failed to read fence " + runId + ": claim side fails closed", ex);
        }
    }

    /**
     * 认领者实例标识（null=未认领）。值里的 {@code <epoch>|} 前缀在此剥掉。
     */
    public String claimedBy(String runId, String toolCallId) {
        Object value = this.redis.opsForHash().get(claimKey(runId), toolCallId);
        return value == null ? null : stripEpochPrefix(String.valueOf(value));
    }

    /**
     * 剥 {@code <epoch>|} 前缀：前缀 = 全数字 + 第一个 {@code |}（实例标识不可能长这样）。
     * 不带该前缀的值原样返回（坏值不得被伪造成某个认领者，也不假装认领编号）。
     */
    public static String stripEpochPrefix(String raw) {
        int sep = Strings.CS.indexOf(raw, "|");
        if (sep <= 0) {
            return raw;
        }
        for (int i = 0; i < sep; i++) {
            if (!Character.isDigit(raw.charAt(i))) {
                return raw;
            }
        }
        return StringUtils.substring(raw, sep + 1);
    }

    /**
     * 追加一条执行台账，并把<b>幂等索引</b>与它写在同一个原子步里。
     *
     * <h2>索引是什么、不是什么</h2>
     * 索引 {@code ai:idem:<runId>} 只回答"这个 toolCallId 已经在<b>第几条</b>台账记录里执行过"，
     * <b>不复制 resultText</b>（正文可能很大，且两份正文会出现"索引与台账不一致"）；读侧按
     * {@link #idemFor} 用 {@code LINDEX} 取回原记录，O(N)，N 为索引位置。
     *
     * <h2>原子性</h2>
     * {@code RPUSH} 与 {@code HSETNX}（含两个键的 {@code PEXPIRE}）在一条 Lua 里
     * （{@link #IDEM_PUSH_SCRIPT}）：两步之间崩溃留下的洞正好是"台账有、索引没有 ⇒ 续跑再执行一遍"
     * 这种不可撤销的重复副作用。脚本之后的那次 {@code EXPIRE} 只重复续期台账键
     * （批②滑动 TTL 的可观测面，幂等、不参与"记录与索引"的原子性）。
     *
     * <h2>索引不完整对账</h2>
     * 索引是"台账 + 索引同一条 Lua"的产物；脚本失败/键被淘汰时会出现"台账有、索引没有"。
     * {@link #idemFor} 未命中索引时回落 {@link #ledgerFor} 的全表扫描，
     * 因此索引<b>缺失</b>只影响快慢，不影响"是否已执行"的判定。
     *
     * <h2>台账不可裁剪</h2>
     * 本方法只 {@code RPUSH}，全类<b>没有</b>对 {@code ai:ledger} 的 {@code LTRIM}/{@code LPOP}：
     * 台账下标是 {@code ai:idem} 索引的指针，裁掉旧条目会让索引指向错记录（重放别人的结果）。
     * 容量只由 {@code app.ai.session-ttl} 的整键过期收敛。
     */
    public void appendLedger(String runId, PendingToolCall pending, String resultText) {
        appendLedger(runId, pending, resultText, null);
    }

    /**
     * 组合写门台账追加：claim 丢失/不可用时 Java 预检 + Lua 同槽 claim 校验双拒写。
     */
    public void appendLedger(String runId, PendingToolCall pending, String resultText, ClaimToken claim) {
        // 续租 fencing 收口批：台账是"已执行"的跨进程判据 —— 丢租后不得追加（B 的台账才是真值），
        // 否则 A 的迟到执行会让续跑回放出一个新主人没有执行过的结果。
        // RT-21：持租但 fence 已被推进（HELD-but-fence-ahead）同样是"没有续跑权"，一并拒写。
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (!isWritePermitted(runId, effectiveClaim, "tool execution ledger append")) {
            return;
        }
        LedgerWrite write = ledgerWrite(runId, pending, resultText);
        try {
            Long pushed = this.redis.execute(IDEM_PUSH_SCRIPT,
                    List.of(ledgerKey(runId), idemKey(runId), claimKeyForRun(runId)), write.json(),
                    write.idemField(), write.indexTail(), String.valueOf(ttlFor(runId).toMillis()),
                    IDEM_META_FIELD_PREFIX, write.metaJson(), claimExpected(effectiveClaim));
            if (pushed != null && pushed < 0L) {
                log.warn("CLAIM_LOST refused ledger append runId={} toolCallId={}", runId, pending.getToolCallId());
                return;
            }
            // 台账键的"整额续期"仍是可观测的一次 EXPIRE（批②的滑动 TTL 契约；脚本内已有 PEXPIRE，
            // 这里只是把同一事实再落到模板面上，幂等、不在判据路径上）。
            this.redis.expire(ledgerKey(runId), ttlFor(runId));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to write execution ledger " + pending.getToolCallId(), ex);
        }
    }

    /**
     * 成功结果的原子落账：取消条件、pending 完成态、台账与幂等索引在同一条 Lua 中推进。
     * 返回 false 仅表示只读工具在落账前已见取消；其它条件冲突按状态不可知抛出。
     */
    public boolean isExecutionCompletedWithLedger(String runId, PendingToolCall pending, String resultText,
                                                  long claimedEpoch, String claimedBy, boolean respectCancel) {
        return isExecutionCompletedWithLedger(runId, pending, resultText, claimedEpoch, claimedBy, respectCancel,
                null);
    }

    public boolean isExecutionCompletedWithLedger(String runId, PendingToolCall pending, String resultText,
                                                  long claimedEpoch, String claimedBy, boolean respectCancel,
                                                  ClaimToken claim) {
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (!isWritePermitted(runId, effectiveClaim, "tool execution completion with ledger")) {
            throw new AiStateUnavailableException("Cannot confirm resume authority; refusing to settle execution result " + pending.getToolCallId());
        }
        LedgerWrite write = ledgerWrite(runId, pending, resultText);
        String expectedClaim = claimedEpoch + "|" + claimedBy;
        try {
            List<?> result = this.redis.execute(COMPLETE_EXECUTION_WITH_LEDGER_SCRIPT,
                    List.of(pendingKey(runId), claimKey(runId), fenceKey(runId), ledgerKey(runId), idemKey(runId),
                            CancellationRegistry.cancelKey(runId), claimKeyForRun(runId)),
                    pending.getToolCallId(), expectedClaim, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending),
                    String.valueOf(ttlFor(runId).toMillis()), String.valueOf(claimedEpoch), write.json(),
                    write.idemField(), write.indexTail(), IDEM_META_FIELD_PREFIX, write.metaJson(),
                    respectCancel ? "1" : "0", claimExpected(effectiveClaim));
            if (result != null && CollectionUtils.size(result) >= 2) {
                String outcome = String.valueOf(result.get(1));
                if (Objects.equals("CANCELLED", outcome)) {
                    return false;
                }
                if (Objects.equals("CLAIM_LOST", outcome)) {
                    throw new AiStateUnavailableException("Claim lost while settling execution result "
                            + pending.getToolCallId() + ": CLAIM_LOST");
                }
            }
            if (result == null || CollectionUtils.size(result) < 2 || ((Number) result.getFirst()).longValue() != 1L) {
                String outcome = result == null || CollectionUtils.size(result) < 2 ? "UNKNOWN" : String.valueOf(result.get(1));
                throw new AiStateUnavailableException("Atomic execution settlement condition mismatch " + pending.getToolCallId() + ": " + outcome);
            }
            return true;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to atomically write execution result " + pending.getToolCallId(), ex);
        }
    }

    public boolean completeExecutionWithLedger(String runId, PendingToolCall pending, String resultText,
                                               long claimedEpoch, String claimedBy, boolean respectCancel) {
        return isExecutionCompletedWithLedger(runId, pending, resultText, claimedEpoch, claimedBy, respectCancel);
    }

    private record LedgerWrite(String json, String idemField, String indexTail, String metaJson) {
    }

    private LedgerWrite ledgerWrite(String runId, PendingToolCall pending, String resultText) {
        long atMs = System.currentTimeMillis();
        String toolCallId = pending.getToolCallId();
        String idemField = idemField(runId, toolCallId);
        String executedBy = ObjectUtils.getIfNull(pending.getExecutedBy(), this.instanceId);
        String outcome = pending.effectiveOutcome().wire();
        String code = pending.effectiveCode();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("atMs", Long.toString(atMs));
        record.put("at", Instant.now().toString());
        record.put("executedBy", executedBy);
        record.put("toolCallId", toolCallId);
        record.put("name", pending.getName());
        record.put("kind", pending.getKind());
        record.put("outcome", outcome);
        record.put("code", code);
        record.put("preflightHash", pending.getPreflight() == null ? null
                : pending.getPreflight().get("reportHash"));
        record.put("epoch", Long.toString(pending.getClaimedEpoch() > 0L ? pending.getClaimedEpoch() : heldRunEpoch(runId)));
        record.put("idemKey", idemField);
        record.put("resultText", resultText);
        record.put("resultTruncated", pending.isResultTruncated());
        if (pending.getCreatedTaskId() != null) {
            record.put(PendingToolCall.CREATED_TASK_ID, String.valueOf(pending.getCreatedTaskId()));
        }
        if (pending.getCreatedJobId() != null) {
            record.put(PendingToolCall.CREATED_JOB_ID, String.valueOf(pending.getCreatedJobId()));
        }
        try {
            String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(record);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("name", pending.getName());
            meta.put("atMs", Long.toString(atMs));
            meta.put("toolCallId", toolCallId);
            String metaJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(meta);
            String indexTail = outcome + "|" + StringUtils.defaultString(code) + "|" + executedBy + "|" + atMs;
            return new LedgerWrite(json, idemField, indexTail, metaJson);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize execution ledger " + toolCallId, ex);
        }
    }

    public List<Map<String, Object>> ledger(String runId) {
        List<String> raw = this.redis.opsForList().range(ledgerKey(runId), 0, -1);
        List<Map<String, Object>> out = new ArrayList<>();
        if (CollectionUtils.isEmpty(raw)) {
            return out;
        }
        for (String item : raw) {
            try {
                out.add(AiJsonUtils.OBJECT_MAPPER.readValue(item, new TypeReference<Map<String, Object>>() {
                }));
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to read execution ledger: " + item, ex);
            }
        }
        return out;
    }

    /**
     * 该 toolCallId 是否已经真实执行完成（跨进程口径，判据 = 台账）。
     */
    public Map<String, Object> ledgerFor(String runId, String toolCallId) {
        if (toolCallId == null) {
            return Map.of();
        }
        for (Map<String, Object> record : ledger(runId)) {
            if (Objects.equals(toolCallId, record.get("toolCallId"))) {
                return record;
            }
        }
        return Map.of();
    }

    /**
     * 取该 toolCallId 的台账记录：<b>先查幂等索引（O(1)），未命中再回落全表扫描</b>
     * （与台账同一步）。
     *
     * <p>三条路径：
     * <ol>
     * <li>索引命中 → {@code LINDEX} 取回原记录（一次 {@code HGET} + 一次 {@code LINDEX}，O(N)，N 为到达该索引需遍历的元素数；索引之后的元素不增加成本，但成本随台账前缀线性增长）；</li>
     * <li>索引未命中（索引写入失败 / 键被淘汰）→ {@link #ledgerFor} 扫描（结果与索引路径同形）；</li>
     * <li>索引命中但取不回（下标越界/记录被删/JSON 坏）→ 同样回落扫描：索引只是加速面，
     * <b>台账才是判据</b>，索引坏掉不能把"已执行"报成"没执行"（那会导致重复副作用）；</li>
     * <li>索引命中但<b>指向别人的记录</b>（下标错位/索引被污染）→ 仍回落扫描（B23L1 批③b 复审 M-1）：
     * 重放必须"谁的结果回给谁"，把别人的执行结论当成本调用结果，比"没查到"更危险。</li>
     * </ol>
     */
    public Map<String, Object> idemFor(String runId, String toolCallId) {
        if (toolCallId == null) {
            return Map.of();
        }
        String field = idemField(runId, toolCallId);
        String indexed;
        try {
            Object raw = this.redis.opsForHash().get(idemKey(runId), field);
            indexed = Objects.toString(raw, null);
        } catch (Exception ex) {
            if (LogSampling.canAcquire("idempotency-index-read")) {
                log.warn("idempotency index read failed runId={} "
                        + "toolCallId={} (falling back to ledger scan)", runId, toolCallId, ex);
            }
            indexed = null;
        }
        if (indexed != null) {
            Long index = listIndexOf(indexed);
            Map<String, Object> record = index == null ? Map.of() : recordAt(runId, index);
            if (MapUtils.isNotEmpty(record) && isMatchesToolCall(record, toolCallId)) {
                return record;
            }
            if (MapUtils.isNotEmpty(record)) {
                // 索引指向<b>别人的</b>记录（下标错位/索引被污染）时绝不能把它当成本调用的结果 ——
                // 那会把 A 的产物交给 B（重放错了副作用结论比"没查到"更危险）。回落扫描由记录自身定身份。
                log.warn("idempotency index misaligned runId={} toolCallId={} index={} "
                                + "(index belongs to toolCallId={}; falling back to ledger scan)", runId,
                        toolCallId, indexed, record.get("toolCallId"));
            } else if (LogSampling.canAcquire("idempotency-index-record-missing")) {
                log.warn("idempotency index hit but record not retrievable runId={} "
                        + "toolCallId={} index={} (falling back to ledger scan)", runId, toolCallId, indexed);
            }
        }
        return ledgerFor(runId, toolCallId);
    }

    public String readToolResult(String runId, String sessionId, String toolCallId, Integer offset, Integer maxChars) {
        if (StringUtils.isBlank(runId) || StringUtils.isBlank(sessionId)
                || StringUtils.isBlank(toolCallId)) {
            throw new ConflictException(ToolOutcome.CODE_ILLEGAL_ARGUMENT, "Run, session, or tool call identifier required for result read-back is missing");
        }
        int from = ObjectUtils.getIfNull(offset, 0);
        int limit = ObjectUtils.getIfNull(maxChars, 4000);
        if (from < 0 || limit < 2 || limit > 8000) {
            throw new ConflictException(ToolOutcome.CODE_ILLEGAL_ARGUMENT,
                    "Invalid page cursor: offset must be >=0 and page size must be between 2 and 8000 characters");
        }
        RequestContextUtils.require();
        try {
            return readToolResultInContext(runId, sessionId, toolCallId, from, limit);
        } catch (ConflictException | ResourceNotFoundException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("read_tool_result failed runId={} toolCallId={} (returning sanitized public error)",
                    runId, toolCallId, ex);
            throw new AiStateUnavailableException("Result is temporarily unreadable; retry later", ex);
        }
    }

    private String readToolResultInContext(String runId, String sessionId, String toolCallId, int from, int limit) {
        SnapshotEvidence evidence = readSnapshotEvidence(runId, toolCallId);
        SnapshotOwner owner = evidence.owner();
        if (owner.state() == SnapshotOwner.State.UNREADABLE) {
            throw new AiStateUnavailableException("Tool result ownership cannot be confirmed; retry later");
        }
        if (owner.state() != SnapshotOwner.State.ATTRIBUTED || !Objects.equals(sessionId, owner.sessionId())) {
            throw new ResourceNotFoundException("The run does not exist under the current identity or read access is denied");
        }
        ToolResultSource source = readToolResultSource(runId, toolCallId);
        String name = source.name();
        String text = source.text();
        if (AiToolNames.KB_TOOLS.contains(name)) {
            throw new ConflictException(ToolOutcome.CODE_ILLEGAL_ARGUMENT,
                    "KB results must use kb_read_doc native offset/next_offset pagination instead of generic result read-back");
        }
        if (text == null) {
            throw new ResourceNotFoundException("This tool call has no result content available for read-back");
        }
        if (!evidence.truncated()) {
            throw new ResourceNotFoundException("This result has no model-side truncation evidence and does not support read-back");
        }
        int originalChars = StringUtils.length(text);
        if (from > originalChars || (from > 0 && from < originalChars
                && Character.isLowSurrogate(text.charAt(from)) && Character.isHighSurrogate(text.charAt(from - 1)))) {
            throw new ConflictException(ToolOutcome.CODE_ILLEGAL_ARGUMENT,
                    "Page offset exceeds the result length or splits a surrogate pair: " + from);
        }
        int end = (int) Math.min(originalChars, (long) from + limit);
        if (end < originalChars && end > from && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        String content = StringUtils.substring(text, from, end);
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("toolCallId", toolCallId);
        page.put("name", name);
        page.put("offset", from);
        page.put("maxChars", limit);
        page.put("originalChars", originalChars);
        page.put("returnedChars", StringUtils.length(content));
        page.put("nextOffset", end < originalChars ? end : null);
        page.put("content", content);
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(page);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize tool result page", ex);
        }
    }

    private record ToolResultSource(String name, String text) {
    }

    private ToolResultSource readToolResultSource(String runId, String toolCallId) {
        Map<String, Object> record = idemFor(runId, toolCallId);
        if (MapUtils.isNotEmpty(record)) {
            return new ToolResultSource(Objects.toString(record.get("name"), ""),
                    record.get("resultText") instanceof String value ? value : null);
        }
        PendingToolCall pending = pending(runId, toolCallId);
        if (pending == null || !pending.resolved()) {
            throw new ResourceNotFoundException("No settled tool result exists in the current run");
        }
        return new ToolResultSource(StringUtils.defaultString(pending.getName()), pending.getResultText());
    }

    private record SnapshotEvidence(SnapshotOwner owner, boolean truncated) {
    }

    private record ToolResponseEvidence(String responseData) {
    }

    /**
     * 一次原始 JSON 读取同时完成归属与截断证据校验；不物化整份 RunSnapshot。
     */
    private SnapshotEvidence readSnapshotEvidence(String runId, String toolCallId) {
        String raw;
        try {
            raw = this.redis.opsForValue().get(runKey(runId));
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Tool result ownership cannot be confirmed; retry later", ex);
        }
        if (raw == null) {
            return new SnapshotEvidence(SnapshotOwner.missing(), false);
        }
        String sessionId = null;
        try (JsonParser parser = AiJsonUtils.OBJECT_MAPPER.getFactory().createParser(raw)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return new SnapshotEvidence(SnapshotOwner.unreadable(), false);
            }
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (Objects.equals("sessionId", field)) {
                    if (value == JsonToken.VALUE_STRING) {
                        sessionId = parser.getText();
                    } else if (value != JsonToken.VALUE_NULL) {
                        return new SnapshotEvidence(SnapshotOwner.unreadable(), false);
                    }
                } else if (Objects.equals("messageJson", field)) {
                    parser.skipChildren();
                } else {
                    parser.skipChildren();
                }
            }
        } catch (Exception ex) {
            log.warn("read_tool_result snapshot evidence unreadable runId={} toolCallId={} (fail closed)",
                    runId, toolCallId, ex);
            throw new AiStateUnavailableException("Cannot confirm tool result ownership", ex);
        }
        SnapshotOwner owner = sessionId == null ? SnapshotOwner.absent() : SnapshotOwner.attributed(sessionId);
        return new SnapshotEvidence(owner, isPendingTruncated(runId, toolCallId));
    }

    /**
     * 截断证据来自本轮待决/幂等记录（{@code resultTruncated} 字段，与模型信封同一截断判定）。
     */
    private boolean isPendingTruncated(String runId, String toolCallId) {
        try {
            PendingToolCall pending = pending(runId, toolCallId);
            if (pending != null) {
                return pending.isResultTruncated();
            }
            Map<String, Object> ledger = idemFor(runId, toolCallId);
            return ledger != null && BooleanUtils.isTrue((Boolean) ledger.get("resultTruncated"));
        } catch (RuntimeException ex) {
            log.warn("read_tool_result truncation evidence unreadable runId={} toolCallId={} (fail closed)",
                    runId, toolCallId, ex);
            return false;
        }
    }

    /**
     * 顺序流式扫描并保留最后一个目标 TOOL 响应的截断结论；任何损坏证据均失败关闭。
     */
    private boolean isReadTruncationEvidence(JsonParser parser, String toolCallId) throws Exception {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw new IllegalStateException("messageJson must be an array");
        }
        boolean truncated = false;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() != JsonToken.VALUE_STRING) {
                throw new IllegalStateException("messageJson entry must be a string");
            }
            Boolean candidate = getMessageTruncationEvidence(parser.getText(), toolCallId);
            if (candidate != null) {
                truncated = candidate;
            }
        }
        return truncated;
    }

    private Boolean getMessageTruncationEvidence(String rawMessage, String toolCallId) throws Exception {
        try (JsonParser parser = AiJsonUtils.OBJECT_MAPPER.getFactory().createParser(rawMessage)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalStateException("messageJson entry must contain an object");
            }
            String type = null;
            ToolResponseEvidence candidate = null;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (Objects.equals("type", field)) {
                    if (value != JsonToken.VALUE_STRING) {
                        throw new IllegalStateException("message type must be a string");
                    }
                    type = parser.getText();
                } else if (Objects.equals("toolResponses", field)) {
                    if (Objects.equals(org.springframework.ai.chat.messages.MessageType.TOOL.name(), type)) {
                        candidate = readToolResponseEvidence(parser, toolCallId);
                    } else {
                        parser.skipChildren();
                    }
                } else {
                    parser.skipChildren();
                }
            }
            if (!Objects.equals(org.springframework.ai.chat.messages.MessageType.TOOL.name(), type)
                    || candidate == null) {
                return null;
            }
            return isReadEnvelopeTruncated(candidate.responseData());
        }
    }

    private ToolResponseEvidence readToolResponseEvidence(JsonParser parser, String toolCallId) throws Exception {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw new IllegalStateException("toolResponses must be an array");
        }
        ToolResponseEvidence candidate = null;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() != JsonToken.START_OBJECT) {
                throw new IllegalStateException("tool response must be an object");
            }
            if (candidate != null) {
                parser.skipChildren();
                continue;
            }
            boolean matches = false;
            String responseData = null;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (Objects.equals("id", field)) {
                    if (value != JsonToken.VALUE_STRING) {
                        throw new IllegalStateException("tool response id must be a string");
                    }
                    matches = Objects.equals(toolCallId, parser.getText());
                } else if (Objects.equals("responseData", field) && matches) {
                    if (value == JsonToken.VALUE_STRING) {
                        responseData = parser.getText();
                    } else if (value != JsonToken.VALUE_NULL) {
                        throw new IllegalStateException("tool response data must be a string");
                    }
                } else {
                    parser.skipChildren();
                }
            }
            if (matches) {
                candidate = new ToolResponseEvidence(responseData);
            }
        }
        return candidate;
    }

    private boolean isReadEnvelopeTruncated(String responseData) throws Exception {
        String json = ToolResultEnvelope.unwrapModelJson(responseData);
        if (StringUtils.isBlank(json)) {
            return false;
        }
        try (JsonParser parser = AiJsonUtils.OBJECT_MAPPER.getFactory().createParser(json)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalStateException("tool result envelope must be an object");
            }
            boolean truncated = false;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (Objects.equals("truncated", field)) {
                    if (value == JsonToken.VALUE_TRUE) {
                        truncated = true;
                    } else if (value == JsonToken.VALUE_FALSE) {
                        truncated = false;
                    } else {
                        return false;
                    }
                } else {
                    parser.skipChildren();
                }
            }
            return truncated;
        }
    }

    /**
     * 索引指向的记录是否<b>就是</b>请求的 {@code toolCallId}（错位/字段缺失一律 false ⇒ 回落扫描）。
     */
    private static boolean isMatchesToolCall(Map<String, Object> record, String toolCallId) {
        Object recordId = record.get("toolCallId");
        return recordId != null && Objects.equals(toolCallId, String.valueOf(recordId));
    }

    /**
     * 索引值的下标段（{@code <listIndex>|<outcome>|...}；坏值返回 null）。
     */
    private static Long listIndexOf(String indexed) {
        return NumberUtils.createLong(StringUtils.substringBefore(indexed, "|"));
    }

    /**
     * 台账第 {@code index} 条（越界/读不出来返回空 Map）。
     */
    private Map<String, Object> recordAt(String runId, long index) {
        if (index < 0L) {
            return Map.of();
        }
        try {
            String item = this.redis.opsForList().index(ledgerKey(runId), index);
            if (item == null) {
                return Map.of();
            }
            return AiJsonUtils.OBJECT_MAPPER.readValue(item, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception ex) {
            if (LogSampling.canAcquire("ledger-read-by-index")) {
                log.warn("ledger read by index failed runId={} index={}", runId, index, ex);
            }
            return Map.of();
        }
    }

    /**
     * 工具名 → 执行次数（"恰好一次"的对账口径）。
     *
     * <p><b>读投影而不是读正文</b>（C65）：正常路径只读 {@code ai:idem} 里的
     * {@link #IDEM_META_FIELD_PREFIX 元数据投影}（{@code name/atMs/toolCallId}）与台账长度，
     * <b>不把整份 {@code ai:ledger}（含 resultText 正文）拉过网络、也不重复解析</b>。
     *
     * <p><b>回落</b>：投影不完整（下标不连续 / 条数与 {@code LLEN} 对不上 / 值解析失败）时，
     * 按台账全表扫描 {@link #ledger(String)}。回落判据是"投影必须逐下标覆盖整份台账"，
     * 因此条目与投影混排也不会少计；这是索引不完整对账，不做任何数据迁移。
     *
     * <p><b>故障分级</b>：连接/超时等数据访问资源故障<b>直接抛出</b>，不回落 —— 回落只会把同一次故障
     * 再等一遍（见 {@link #ledgerMetadata}）。
     */
    public Map<String, Integer> ledgerCounts(String runId) {
        LedgerMetadataRead metadata = ledgerMetadata(runId);
        return ledgerCountsOf(metadata.isAvailable() ? metadata.records() : ledger(runId));
    }

    /**
     * 已读出的台账/投影记录按 {@code name} 计数（同一份记录只解析一次，例如 {@code describe}）。
     */
    public static Map<String, Integer> ledgerCountsOf(List<Map<String, Object>> records) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map<String, Object> record : records) {
            out.merge(String.valueOf(record.get("name")), 1, Integer::sum);
        }
        return out;
    }

    /**
     * 自 {@code sinceMs} 起新增的台账条数（韧性棒的重试副作用判定口径：<b>本次尝试</b>内是否有
     * 真实执行完成）。用"执行完成时刻"（{@code atMs}）而非认领时刻，是因为"执行已完成"才是
     * 不可撤销的副作用；仍在执行中的窗口由 {@link #claimedBy} 与
     * {@code ToolActivityBeacon} 覆盖。
     *
     * <p>与 {@link #ledgerCounts(String)} 同一投影/回落口径：正常路径只读小型元数据投影，
     * 不传输 {@code resultText}；投影不完整时回落台账全表扫描，连接/超时等资源故障直接抛出。
     */
    public int ledgerCountSince(String runId, long sinceMs) {
        LedgerMetadataRead metadata = ledgerMetadata(runId);
        return countLedgerSince(metadata.isAvailable() ? metadata.records() : ledger(runId), sinceMs);
    }

    private static int countLedgerSince(List<Map<String, Object>> records, long sinceMs) {
        int count = 0;
        for (Map<String, Object> record : records) {
            Object atMs = record.get("atMs");
            if (NumberUtils.toLong(String.valueOf(atMs), Long.MIN_VALUE) >= sinceMs) {
                count++;
            }
        }
        return count;
    }

    /**
     * 读取台账的<b>小型元数据投影</b>（{@code ai:idem} 里的 {@code ~meta:<index>} 字段）。
     *
     * <p><b>故障分级</b>：只有<b>数据形态异常</b>（投影缺失 / 投影混排 / 值坏 /
     * 下标错位 / 键类型不对）才以 {@code available=false} 让调用方回落台账扫描；<b>数据访问资源故障</b>
     * （连接不可用、命令超时，可能被 {@code RedisSystemException} 等包装）<b>直接抛出</b>。
     * 理由：回落 {@code LRANGE 0 -1} 并不能修复"Redis 读不到"，只会把同一次连接/超时故障
     * 再等一遍（{@code LLEN} 等一个 {@code spring.data.redis.timeout}，{@code LRANGE} 再等一个），
     * 把请求线程或启动扫描线程的等待时长翻倍。
     *
     * <p><b>投影不完整的留痕</b>：每个回落点只打一条 {@code DEBUG}（含原因），
     * <b>不新增按 runId 的指标</b> —— "这批记录被外部改坏 / 索引写失败"是一次性事实，
     * 按 run 记账会变成无界表。
     *
     * @return 显式投影结果；{@code available=false} 才由调用方回落台账扫描。{@code byIndex} 始终非空，
     * 空 Map 只表示真实空投影（投影缺失 / 投影混排 / 值坏 / 下标错位时不可用）。
     * @throws RuntimeException 连接/超时等数据访问资源故障（原样上抛，不回落）
     */
    private ProjectionRead readProjectionByIndex(String runId, Map<Object, Object> entries) {
        Map<Long, Map<String, Object>> byIndex = new TreeMap<>();
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            String field = Objects.toString(entry.getKey(), "");
            // 索引自身的 field（<runId>:<toolCallId>）不参与投影；UUID runId 不会以 '~' 开头。
            if (!Strings.CS.startsWith(field, IDEM_META_FIELD_PREFIX)) {
                continue;
            }
            long index;
            try {
                index = Long.parseLong(Strings.CS.removeStart(field, IDEM_META_FIELD_PREFIX));
            } catch (NumberFormatException ex) {
                incompleteProjection(runId, "Projection field index is not an integer: " + field, ex);
                return ProjectionRead.unavailable();
            }
            Object raw = entry.getValue();
            if (raw == null) {
                incompleteProjection(runId, "Projection field value is null: " + field);
                return ProjectionRead.unavailable();
            }
            Map<String, Object> meta;
            try {
                meta = AiJsonUtils.OBJECT_MAPPER.readValue(String.valueOf(raw), new TypeReference<Map<String, Object>>() {
                });
            } catch (Exception ex) {
                incompleteProjection(runId, "Projection value is not valid JSON: " + field, ex);
                return ProjectionRead.unavailable();
            }
            if (meta.get("atMs") == null || meta.get("toolCallId") == null) {
                incompleteProjection(runId, "Projection lacks atMs/toolCallId: " + field);
                return ProjectionRead.unavailable();
            }
            byIndex.put(index, meta);
        }
        return new ProjectionRead(true, byIndex);
    }

    private record ProjectionRead(boolean isAvailable, Map<Long, Map<String, Object>> byIndex) {
        private ProjectionRead {
            byIndex = byIndex == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(byIndex));
        }

        private static ProjectionRead unavailable() {
            return new ProjectionRead(false, Map.of());
        }
    }

    private LedgerMetadataRead ledgerMetadata(String runId) {
        long size;
        try {
            Long rawSize = this.redis.opsForList().size(ledgerKey(runId));
            if (rawSize == null) {
                return incompleteProjection(runId, "LLEN returned null");
            }
            size = rawSize;
        } catch (RuntimeException ex) {
            rethrowIfResourceFailure(ex);
            return incompleteProjection(runId, "Failed to read ledger length", ex);
        }
        if (size == 0L) {
            return new LedgerMetadataRead(true, List.of());
        }
        if (size > Integer.MAX_VALUE) {
            return incompleteProjection(runId, "Ledger size exceeds projection range: " + size);
        }
        Map<Object, Object> entries;
        try {
            entries = this.redis.opsForHash().entries(idemKey(runId));
        } catch (RuntimeException ex) {
            rethrowIfResourceFailure(ex);
            return incompleteProjection(runId, "Failed to read projection HASH", ex);
        }
        if (MapUtils.isEmpty(entries)) {
            return incompleteProjection(runId, "Projection fields are absent (index incomplete)");
        }
        ProjectionRead projection = readProjectionByIndex(runId, entries);
        if (!projection.isAvailable()) {
            return incompleteProjection(runId, "Projection fields are invalid");
        }
        Map<Long, Map<String, Object>> byIndex = projection.byIndex();
        if (MapUtils.size(byIndex) != (int) size) {
            return incompleteProjection(runId, "Projection field count " + MapUtils.size(byIndex) + " != ledger length " + size);
        }
        long expected = 0L;
        List<Map<String, Object>> out = new ArrayList<>((int) size);
        for (Map.Entry<Long, Map<String, Object>> entry : byIndex.entrySet()) {
            if (entry.getKey().longValue() != expected) {
                return incompleteProjection(runId, "Projection indexes are not contiguous (missing " + expected + ")");
            }
            out.add(entry.getValue());
            expected++;
        }
        return new LedgerMetadataRead(true, out);
    }

    private record LedgerMetadataRead(boolean isAvailable, List<Map<String, Object>> records) {
        private LedgerMetadataRead {
            records = records == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(records));
        }

        private static LedgerMetadataRead unavailable() {
            return new LedgerMetadataRead(false, List.of());
        }
    }

    /**
     * 台账投影读取的故障分级：数据访问资源故障（连接不可用 / 命令超时）<b>原样上抛</b>；
     * 其余（数据形态异常）由调用方回落全表扫描。
     *
     * <p>判据复用 {@link #isConnectionFailure}（沿 cause 链识别，兼容 {@code RedisSystemException}
     * 包装）—— 与同槽续期"连接类失败立即收手"同一口径。
     */
    private static void rethrowIfResourceFailure(RuntimeException ex) {
        if (isConnectionFailure(ex)) {
            throw ex;
        }
    }

    /**
     * 投影不可用（数据形态异常）⇒ {@code available=false} 触发回落，并留一条节流 {@code WARN} 原因。
     *
     * <p>只打日志、不记账：这条路径的事实是"该 run 的投影不完整"，按 run 记指标会无界增长。
     */
    private static LedgerMetadataRead incompleteProjection(String runId, String reason) {
        if (LogSampling.canAcquire("ledger-projection-incomplete")) {
            log.warn("ledger metadata projection incomplete runId={} ({}; falling back to full scan)", runId, reason);
        } else if (log.isDebugEnabled()) {
            log.debug("ledger metadata projection incomplete runId={} ({}; falling back to full scan)", runId, reason);
        }
        return LedgerMetadataRead.unavailable();
    }

    private static LedgerMetadataRead incompleteProjection(String runId, String reason, Throwable error) {
        if (LogSampling.canAcquire("ledger-projection-incomplete")) {
            log.warn("ledger metadata projection incomplete runId={} ({}; falling back to full scan)", runId, reason,
                    error);
        } else if (log.isDebugEnabled()) {
            log.debug("ledger metadata projection incomplete runId={} ({}; falling back to full scan)", runId, reason,
                    error);
        }
        return LedgerMetadataRead.unavailable();
    }

    /**
     * 取消落地：把该轮**可证明未执行**的挂起条目一次性标为 {@link PendingToolCall#CANCELLED}
     * 且 {@code executed=false}。
     *
     * <p>
     * 为什么重要：取消之后若进程死亡、又被启动续跑拾起，未决条目仍会躺在 Redis 里 ——
     * 若状态还是 {@code PENDING} 而续跑把它们当"待外部输入"，就会永久卡住（或更糟：
     * 被误当"未执行的后端工具"补执行）。取消即落库，跨进程也生效。
     *
     * <p>
     * <b>R1：{@code APPROVED} 且未认领未执行也要收敛</b>。批准（{@code ConfirmGate}）只写决策、
     * 不执行；执行由续跑的认领（{@link #tryClaimExecution}）负责。两步之间用户按停止时，条目
     * 既不是 {@code PENDING}（取消扫描的常规判据不碰），也不该继续挂着一个"随时可被执行"的批准 ——
     * 那正是"取消后仍执行不可逆工具"的一半来源。判据见 {@link #cancellableBeforeExecution}。
     *
     * @return 被改写的条目数
     */
    public int cancelPendings(String runId) {
        int changed = 0;
        for (PendingToolCall pending : pendingsLenient(runId)) {
            if (pending == null || (!Objects.equals(PendingToolCall.PENDING, pending.getStatus())
                    && !Objects.equals(PendingToolCall.APPROVED, pending.getStatus()))) {
                continue;
            }
            pending.setStatus(PendingToolCall.CANCELLED);
            pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.CANCELLED.wire());
            pending.setCode(com.example.configmgr.ai.tool.ToolOutcome.CODE_RUN_CANCELLED);
            pending.setReason("RUN_CANCELLED");
            pending.setExecuted(false);
            pending.setResolvedAtMs(System.currentTimeMillis());
            pending.setResultText("本轮对话已被用户取消，该工具未执行。");
            if (cancelPending(runId, pending)) {
                changed++;
            }
        }
        return changed;
    }

    /**
     * 条件取消一条 pending；当前状态、guard、claim、epoch 与执行证据在 Lua 内复核。
     */
    public boolean cancelPending(String runId, PendingToolCall pending) {
        String decided = PendingToolCall.CANCELLED + "|" + System.currentTimeMillis() + "|" + this.instanceId;
        try {
            List<?> result = this.redis.execute(CANCEL_PENDING_SCRIPT,
                    List.of(pendingKey(runId), decidedKey(runId), claimKey(runId), fenceKey(runId)),
                    pending.getToolCallId(), AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending), decided,
                    String.valueOf(ttlFor(runId).toMillis()), String.valueOf(heldRunEpoch(runId)));
            return CollectionUtils.isNotEmpty(result) && ((Number) result.getFirst()).longValue() == 1L;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to conditionally cancel pending entry " + pending.getToolCallId(), ex);
        }
    }

    /**
     * <b>取消收尾/认领前复核共用的"是否已有执行证据"判据</b>（R1）。
     *
     * <p>证据面 = 条目上的 {@code executed} / {@code claimedAtMs} / {@code claimedEpoch} /
     * {@code executedBy} / {@code executedAtMs}，<b>加上</b>认领表（{@code ai:claim:<runId>}）：
     * 后者覆盖跨实例认领的中间窗口 —— 对方 {@code tryClaimExecution} 的 {@code HSETNX} 已落、
     * 而 {@code ai:pending} 还没回写认领字段。
     *
     * <p>方向：<b>证明不了"没有"就当有</b>（认领表读失败、条目为 null 都返回 true）——
     * 错误方向的代价不对称：把已认领的说成未执行会让取消"抹掉"一次真实副作用。
     */
    public boolean hasExecutionEvidence(String runId, PendingToolCall pending) {
        if (pending == null) {
            return true;
        }
        if (pending.isExecuted() || pending.getClaimedAtMs() > 0L || pending.getClaimedEpoch() > 0L
                || pending.getExecutedBy() != null || pending.getExecutedAtMs() > 0L) {
            return true;
        }
        try {
            return claimedBy(runId, pending.getToolCallId()) != null;
        } catch (RuntimeException ex) {
            log.warn("claim table read failed, treating as existing execution evidence runId={} toolCallId={}", runId,
                    pending.getToolCallId(), ex);
            return true;
        }
    }

    /**
     * <b>取消收尾的可收敛判据</b>（R1）：{@code PENDING}（原口径）或
     * <b>{@code APPROVED} 且可证明未认领未执行</b>。
     *
     * <p><b>只认"零证据"</b>：证据面见 {@link #hasExecutionEvidence}（含跨实例认领表）——
     * 有证据一律<b>不碰</b>。取消不得把一次真实发生的副作用说成没发生，也不得抹掉
     * 正在执行/已完成的结果。
     *
     * <p>认领表读失败同样不碰（证明不了"未认领"就不收敛）；本判据不抛，失败只留 WARN。
     */
    public boolean cancellableBeforeExecution(String runId, PendingToolCall pending) {
        if (pending == null) {
            return false;
        }
        if (!Objects.equals(PendingToolCall.PENDING, pending.getStatus())
                && !Objects.equals(PendingToolCall.APPROVED, pending.getStatus())) {
            return false;
        }
        // 前端认领未执行：认领不等于副作用，取消可以收敛（认领事实保留，不重跑）。
        if (isFrontendClaimedNotExecuted(pending)) {
            return true;
        }
        return !hasExecutionEvidence(runId, pending);
    }

    /**
     * 前端条目"已认领但尚无副作用证据"：{@code executed=false}、无执行完成时刻、无结果文本。
     *
     * <p>用于取消收敛：浏览器动作是否真的完成由结果回灌证明，认领本身只证明谁在执行。
     */
    private static boolean isFrontendClaimedNotExecuted(PendingToolCall pending) {
        return Objects.equals(PendingToolCall.KIND_FRONTEND, pending.getKind())
                && !pending.isExecuted()
                && pending.getExecutedAtMs() <= 0L
                && StringUtils.isBlank(pending.getResultText());
    }

    // ── 已发放序号的外置（T3-2：ai:seq 键） ─────────────────────────────────

    /**
     * 已发放的最大业务 seq（{@code ai:seq:<runId>}；无键/坏值返回 0）。
     *
     * <p>
     * 为什么是独立键：T3-2 起 delta 帧跳过归档，"归档末帧"可能<b>落后</b>于实际发放过的
     * 最大号（长流式轮次几乎必然如此）。跨进程续号的候选因此必须取
     * {@code max(归档末帧, ai:seq)}，本键就是后者的读取口。
     */
    public long lastIssuedSeq(String runId) {
        try {
            String raw = this.redis.opsForValue().get(seqKey(runId));
            return Long.parseLong(ObjectUtils.getIfNull(raw, "0"));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("issued-seq-read")) {
                log.warn("issued seq read failed runId={}", runId, ex);
            }
            return 0L;
        }
    }

    /**
     * 把 {@code ai:seq:<runId>} 的下界<b>抬到</b> {@code floor}（只升不降；失败只 WARN）。
     *
     * <h2>为什么需要它</h2>
     * 快照与序号键可能同时丢失（键被清 / 同槽整族过期）。此时恢复路径拿到的信封里带着"本实例已处置到的
     * 最大 seq"（{@code seqFloor}）。若只恢复快照而不抬 {@code ai:seq}，下一帧会从 1 重新发号，
     * 前端带 {@code lastSeq} 重挂时会把新帧当孤儿丢掉（确认卡正好在这批帧里 ⇒ 卡消失）。
     *
     * <p>单键 Lua 做"比较 + 只升 + 续期"：并发的更大号不会被回拨；已有更大号时只续期。
     * 写权限走 {@link #isWritePermitted(String, String)}（丢租/换主后不得再推进号空间）。
     * 帧存储的下一号由 {@link RedisFrameStore} 的 {@code INCR ai:seq} 给出，
     * 因此抬这一个键即可覆盖当前取号路径。
     *
     * @param floor 下界（{@code <= 0} = 无下界，直接返回）
     */
    public void ensureIssuedSeqAtLeast(String runId, long floor) {
        if (runId == null || floor <= 0L) {
            return;
        }
        if (!isWritePermitted(runId, "business seq floor restore")) {
            return;
        }
        try {
            this.redis.execute(RAISE_SEQ_SCRIPT, List.of(seqKey(runId)), String.valueOf(floor),
                    String.valueOf(ttlFor(runId).toMillis()));
        } catch (Exception ex) {
            log.warn("business seq floor restore failed runId={} floor={}", runId, floor, ex);
        }
    }

    /**
     * 心跳的活动戳（T7 的配套）：{@code ai:beat:<runId>} = 毫秒时刻，TTL 随心跳续期。
     *
     * <p>
     * 为什么不干脆"心跳什么都不写"：会话门判死（{@code RunLiveness}）与续跑扫描都需要
     * "这一轮最近还有人动过"的证据。心跳不入归档后，挂起等人（确认门 2s 一拍）的轮会长时间
     * 没有任何归档帧 —— 一个 STRING 键把"进程还活着"补回来，代价远低于归档一帧。
     *
     * <p>
     * <b>R1-09：心跳只是"进程活着"，不是"业务前进"</b> —— 本方法<b>不</b>推进业务活动锚点
     * （{@link #lastActivityAtMs}）。僵尸接管只认业务活动，否则心跳会把卡死的轮永远养年轻。
     */
    public void touchActivity(String runId) {
        try {
            this.redis.opsForValue().set(beatKey(runId), String.valueOf(System.currentTimeMillis()), ttlFor(runId));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("heartbeat-activity-stamp-write")) {
                log.warn("heartbeat activity stamp write failed runId={}", runId, ex);
            }
        }
    }

    /**
     * <b>业务活动锚点</b>（R1-09）：任何<b>非心跳</b>帧都调用本方法，写
     * {@code ai:activity:<runId>} = 该帧的 {@code atMs}（TTL = session-ttl）。
     *
     * <p>
     * 与 {@link #touchActivity(String)} 的分工是本修复的核心：业务帧推进"这一轮在前进"，心跳只
     * 推进"进程还活着"。僵尸判据读 {@link #lastActivityAtMs(String)}，因此"心跳还在、业务卡死"
     * 仍会被判死并接管。
     *
     * <p>
     * <b>原子单调</b>（I-3）：比较 + 写 + 续期收在一条单键 Lua（{@link #ACTIVITY_TOUCH_SCRIPT}）里，
     * 因此并发/乱序的 {@code atMs} 不会把锚点回拨，且流式热路径只要 1 次往返（不再 GET+SET 两次）。
     * 坏锚点值按 0 处理并覆盖（M-4），不会让该轮的活动锚点失效到 TTL 到期。
     *
     * <p>
     * 时钟域（M-2）：{@code atMs} 是出帧节点的墙钟，判死用本节点 {@code now}；部署需保证 NTP，
     * 偏差应远小于 {@code app.ai.resume.zombie-margin}。写失败只记 debug —— 帧照常投递/落档，
     * 活动证据的兜底在事件日志。
     */
    public void touchBusinessActivity(String runId, long atMs) {
        if (runId == null) {
            return;
        }
        long stamp = atMs > 0L ? atMs : System.currentTimeMillis();
        try {
            this.redis.execute(ACTIVITY_TOUCH_SCRIPT, List.of(activityKey(runId)), String.valueOf(stamp),
                    String.valueOf(ttlFor(runId).toMillis()));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("business-activity-anchor-write")) {
                log.warn("business activity anchor write failed runId={} atMs={}", runId, atMs, ex);
            }
        }
    }

    /**
     * 心跳活动戳键名（诊断/取证可直读）。带身份段（单键命令，无 tag）。
     */
    public String beatKey(String runId) {
        return TenantKeyScope.scoped(BEAT_PREFIX, runId);
    }

    /**
     * <b>轮内预算 armed 的持久化</b>。
     *
     * <p>armed 若只活在 {@code ToolActivityBeacon}（进程内加速态），park 退出与续跑入口都会清信标，
     * 于是"挂起后恢复 = 预算重新开始"，与"本轮预算"（步数类预算一律<b>继续累计</b>、绝不重置）的
     * 口径相反。这里把两个事实写进<b>已有的</b>轮次快照（同一键族、同一 TTL、不新增键、不碰 DB）：
     * <ul>
     * <li>{@code budgetArmedAtMs}：武装时刻（0 = 未武装）；</li>
     * <li>{@code budgetSkippedBatches}：武装后被拦下的工具批次数（到顶仍按既有上界收尾）。</li>
     * </ul>
     *
     * <p><b>只升不降</b>：{@code Math.max(现值, 新值)} —— 并发/迟到写入不得把已武装改回未武装，
     * 也不得把已拦下的批次数改小（那等于给模型"再来几批"的额度）。
     *
     * <p><b>失败姿态</b>：写不进去只 WARN，不打断工具循环。代价是恢复后按真值/估算重判一次预算
     * （最坏情况是<b>多判一次</b>，不是漏判），与信标类注"不承载可恢复状态"的原口径一致 ——
     * 这条持久化只是在能写时把"本轮预算"钉住。
     */
    public void markTurnBudget(String runId, long armedAtMs, int skippedBatches) {
        if (runId == null) {
            return;
        }
        try {
            RunSnapshot snapshot = get(runId);
            if (snapshot == null || RunSnapshot.isTerminal(snapshot.getStatus())) {
                return;
            }
            int currentSkipped = snapshot.getBudgetSkippedBatches();
            long currentArmed = snapshot.getBudgetArmedAtMs();
            long nextArmed = Math.max(currentArmed, armedAtMs);
            int nextSkipped = Math.max(currentSkipped, skippedBatches);
            if (nextArmed == currentArmed && nextSkipped == currentSkipped) {
                return;
            }
            snapshot.setBudgetArmedAtMs(nextArmed);
            snapshot.setBudgetSkippedBatches(nextSkipped);
            isPersist(snapshot);
        } catch (RuntimeException ex) {
            log.warn("in-turn budget armed snapshot write failed runId={} "
                            + "armedAtMs={} skippedBatches={} (tool loop not interrupted)", runId,
                    armedAtMs, skippedBatches, ex);
        }
    }

    // ── 会话级键族登记表（唯一所有权：本类） ────────────────────────────────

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
     * run 级键的键名装配器（与本类及 {@link CancellationRegistry} 的公开键方法一一对应）。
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

    private static List<RunKey> runKeys() {
        List<RunKey> keys = new ArrayList<>();
        addHeartbeatKeys(keys);
        addReadKeys(keys);
        addWriteKeys(keys);
        return List.copyOf(keys);
    }

    private static void addHeartbeatKeys(List<RunKey> keys) {
        // 1) 挂起期心跳面（9 类）：会话活着，卡的后台数据就活着
        keys.add(new RunKey(RUN_PREFIX, runId -> runScopedKey(RUN_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "轮快照（含挂起中的 assistant(tool_calls)）"));
        keys.add(new RunKey(RUN_STATE_PREFIX, runId -> runScopedKey(RUN_STATE_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "轻量状态键（判活/取消优先守卫；与快照同槽同寿）"));
        keys.add(new RunKey(PENDING_PREFIX, runId -> runScopedKey(PENDING_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "待决条目（人的决策落点）"));
        keys.add(new RunKey(SEQ_PREFIX, runId -> runScopedKey(SEQ_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "已发放序号（差量补发锚点，与 RedisFrameStore#seqKey 同键）"));
        keys.add(new RunKey(XEVENTS_PREFIX, runId -> runScopedKey(XEVENTS_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "事件日志 Stream（回放真值，与 RedisFrameStore#streamKey 同键）"));
        keys.add(new RunKey(RedisFrameStore.XTRIM_PREFIX, runId -> runScopedKey(RedisFrameStore.XTRIM_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "归档裁剪低水位（只升不降；随真实活动续期，只续现存键）"));
        keys.add(new RunKey(UI_SNAPSHOT_PREFIX, runId -> runScopedKey(UI_SNAPSHOT_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "UI 恢复快照（整体替换；与 ai:run 同槽同寿）"));
        keys.add(new RunKey(UI_SNAPSHOT_VERSION_PREFIX, runId -> runScopedKey(UI_SNAPSHOT_VERSION_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "UI 快照版本（CAS/fence 对账；与快照同槽同寿）"));
        keys.add(new RunKey(TERMINAL_OUTBOX_PREFIX, runId -> runScopedKey(TERMINAL_OUTBOX_PREFIX, runId),
                List.of(Renewal.HEARTBEAT), "终态待转发 outbox（relay 未完成前与 run 同寿）"));
    }

    private static void addReadKeys(List<RunKey> keys) {
        // 2) 读侧续期面追加（契约位 / 决策 guard / fence / 取消信号）
        keys.add(new RunKey(REQ_PREFIX, runId -> runScopedKey(REQ_PREFIX, runId),
                List.of(Renewal.READ), "请求帧已发位（L0 契约位）"));
        keys.add(new RunKey(DECIDED_PREFIX, runId -> runScopedKey(DECIDED_PREFIX, runId),
                List.of(Renewal.READ), "决策 guard / WAL"));
        keys.add(new RunKey(FENCE_RUN_PREFIX, runId -> runScopedKey(FENCE_RUN_PREFIX, runId),
                List.of(Renewal.READ), "fence 号（与快照同寿、同槽，防号被推回）"));
        keys.add(new RunKey(LeaseService.EPOCH_PREFIX, runId -> runScopedKey(LeaseService.EPOCH_PREFIX, runId),
                List.of(Renewal.READ), "取号计数器（per-run、与租约键同槽；与 fence 同面同寿）"));
        keys.add(new RunKey(CancellationRegistry.CANCEL_PREFIX, CancellationRegistry::cancelKey,
                List.of(Renewal.READ), "取消标志（带身份段；随会话共亡）"));
    }

    private static void addWriteKeys(List<RunKey> keys) {
        // 3) 随写续期（只登记）
        keys.add(new RunKey(BEAT_PREFIX, runId -> TenantKeyScope.scoped(BEAT_PREFIX, runId),
                List.of(Renewal.WRITE), "心跳活动戳（裸前缀 + 身份段，与本类 beatKey 同键）"));
        keys.add(new RunKey(ACTIVITY_PREFIX, runId -> TenantKeyScope.scoped(ACTIVITY_PREFIX, runId),
                List.of(Renewal.WRITE), "业务活动锚点（非心跳；裸前缀 + 身份段，与本类 activityKey 同键）"));
        keys.add(new RunKey(LEDGER_PREFIX, runId -> runScopedKey(LEDGER_PREFIX, runId),
                List.of(Renewal.WRITE), "工具执行台账（与幂等索引同槽；只追加、永不 LTRIM）"));
        keys.add(new RunKey(IDEM_PREFIX, runId -> runScopedKey(IDEM_PREFIX, runId),
                List.of(Renewal.WRITE), "幂等索引（与台账同槽；同一 HASH 内承载计数用元数据投影 ~meta:）"));
        keys.add(new RunKey(CLAIM_PREFIX, runId -> runScopedKey(CLAIM_PREFIX, runId),
                List.of(Renewal.WRITE), "工具执行认领位（持久执行证据；随会话续期，不是短租约）"));
        keys.add(new RunKey(SettlementObservationStore.KEY_PREFIX,
                runId -> TenantKeyScope.scoped(SettlementObservationStore.KEY_PREFIX, runId),
                List.of(Renewal.WRITE), "工具结算观测位（裸前缀 + 身份段；随会话续期）"));
    }

    private static List<Entry> buildEntries() {
        List<Entry> all = new ArrayList<>();
        for (RunKey key : RUN_KEYS) {
            all.add(new Entry(key.prefix(), sampleKey(key.prefix()), Scope.RUN, key.renewals(), key.note()));
        }
        // session 级：键名带 sessionId（不是 runId），续期随各自写/读路径
        all.add(new Entry(SESSION_CURRENT_PREFIX, SESSION_CURRENT_PREFIX + "<sessionId>",
                Scope.SESSION, List.of(Renewal.WRITE), "session → 当前挂起轮索引"));
        all.add(new Entry(CONTEXT_PREFIX, CONTEXT_PREFIX + "<sessionId>", Scope.SESSION,
                List.of(Renewal.WRITE), "上下文真值 HASH"));
        all.add(new Entry(CONTEXT_LEDGER_PREFIX, CONTEXT_LEDGER_PREFIX + "<sessionId>",
                Scope.SESSION, List.of(Renewal.WRITE), "压缩事件台账 LIST"));
        all.add(new Entry(SAFETY_PREFIX, SAFETY_PREFIX + "<sessionId>", Scope.SESSION,
                List.of(Renewal.WRITE), "安全事件台账 LIST"));
        all.add(new Entry(RedisFeedbackStore.KEY_PREFIX,
                RedisFeedbackStore.KEY_PREFIX + "<tenantId>:<userId>:<sessionId>", Scope.SESSION,
                List.of(Renewal.WRITE), "对话内赞踩反馈 HASH（field=messageId；写时内容 TTL，随既有 TTL 回收）"));
        all.add(new Entry(CreateTaskDraftStore.KEY_PREFIX,
                CreateTaskDraftStore.KEY_PREFIX + "{<tenantId>:<userId>:session:<sessionId>}", Scope.SESSION,
                List.of(Renewal.WRITE), "create_task 候选草案 HASH（字段 = taskId；随既有 TTL 回收）"));
        return Collections.unmodifiableList(all);
    }

    /**
     * 登记样例键（<b>静态生成，不读线程身份</b>）：类加载发生在任意线程上，不能调用按当前上下文
     * 拼键的真实入口；run 级键改用固定的合法样例 runId（会话槽由 runId 自带），
     * 取号计数器按同一合法 runId 展示为 {@code ai:lease:epoch:{c:<cid>}:<runId>}；
     * 单键身份键用固定身份占位，只服务文档/断言里的键形展示。
     */
    private static String sampleKey(String prefix) {
        if (Objects.equals(BEAT_PREFIX, prefix) || Objects.equals(ACTIVITY_PREFIX, prefix)
                || Objects.equals(SettlementObservationStore.KEY_PREFIX, prefix)) {
            return TenantKeyScope.scoped(prefix, 1L, 1L, "<runId>");
        }
        return RunKeyScope.scoped(prefix, SAMPLE_RUN_ID);
    }

    /**
     * 全部登记（run 级 20 条 + session 级 6 条）。会话活动续期游标已废弃，不再登记。
     */
    public static List<Entry> entries() {
        return ENTRIES;
    }

    /**
     * 某一续期面的 run 级键装配器（顺序稳定 = 心跳 9 类先、读侧追加在后）。
     *
     * <p>只返回 run 级：session 级键（`*:<sessionId>`）在续期点由调用方单独处理
     * （{@link #renewSessionCurrent}），因为它的入参是 sessionId 而不是 runId。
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

    /**
     * 挂起数据自有 TTL 面：轮快照、轻量状态、待决条目、事件日志和已发放序号。
     * 仅供明确用户读侧的续期路径使用；ConfirmGate 后台心跳不得调用本方法续期 26 小时会话内容数据。
     *
     * <p>Redis {@code EXPIRE} 对不存在的键是无操作（不报错），故本方法对"尚未写出"的键安全。
     * 单个键失败已在 {@link #renew} 内逐键隔离（I-3：连接类失败提前收手），本方法不再整面抛出。
     */
    public void renewSuspensionTtl(String runId) {
        if (runId == null) {
            return;
        }
        Duration ttl = ttlFor(runId);
        try {
            renew(runId, ttl, Renewal.HEARTBEAT);
        } catch (Exception ex) {
            // 只剩取键/计数等非 Redis 异常（单键 Redis 失败已在下层吞掉并计数）
            if (LogSampling.canAcquire("suspended-renew-key-build")) {
                log.warn("suspended renew key build/count failed runId={}", runId, ex);
            }
        }
    }

    /**
     * 按登记表续期一个续期面（超时面治理批① 第 11 项）：键清单来自
     * {@link #renewalKeys(Renewal)}，本方法只负责发到期时间。
     *
     * <p>Redis {@code EXPIRE} 对不存在的键是无操作（不报错），故"该键还没写出"不构成错误。
     * <b>L-139：逐键隔离</b> —— 一个键失败（Cluster 下 MOVED/TRYAGAIN、单节点故障）不得让排在
     * 后面的键全部不续期；每次失败计入 {@link RedisDegradation#L139_RENEW_KEY}。
     *
     * <p><b>RTT 收口（Cluster 安全）</b>：同槽的键合成一条 {@link #RENEW_SAME_SLOT_SCRIPT}。
     * 分组键 = hash tag；取消标志与工具认领共用 run tag，可与同轮其它键合批。不带 tag 的键仍各自成组，
     * 绝不混进同一条多键脚本 —— 那正是 Cluster 的 {@code CROSSSLOT}。脚本不可用时退回逐键 {@code EXPIRE}。
     *
     * <p><b>I-3：连接类失败立即收手。</b>连接挂死时每次 Redis 往返都要等到
     * {@code spring.data.redis.timeout}（2s）；分组后最坏是「组数 × 超时」（心跳面 1 组、
     * 读取面 2 组），不分组则 11 个键 = 22s，会把确认门心跳和请求线程拖垮。因此识别到连接类异常
     * （{@link DataAccessResourceFailureException} / {@link QueryTimeoutException}）后不再尝试，
     * 剩余键计入 {@link RedisDegradation#L139_RENEW_NOT_ATTEMPTED}；其它单键异常仍继续。
     */
    private void renew(String runId, Duration ttl, Renewal renewal) {
        if (this.redis == null) {
            // 进程内替身（InMemoryRunStore）：没有可续期的外置键
            return;
        }
        List<Function<String, String>> builders = renewalKeys(renewal);
        if (CollectionUtils.isEmpty(builders)) {
            return;
        }
        List<String> keys = new ArrayList<>(CollectionUtils.size(builders));
        for (Function<String, String> builder : builders) {
            keys.add(builder.apply(runId));
        }
        renewKeyGroups(runId, ttl, keys);
    }

    private void renewKeyGroups(String runId, Duration ttl, List<String> keys) {
        int total = CollectionUtils.size(keys);
        int attempted = 0;
        for (List<String> group : groupBySlot(keys)) {
            if (CollectionUtils.size(group) > 1) {
                try {
                    if (isRenewSameSlot(group, ttl)) {
                        attempted += CollectionUtils.size(group);
                        continue;
                    }
                } catch (RuntimeException ex) {
                    // 脚本里的连接类失败：与逐键路径同口径 —— 记一次键失败，剩余键不再逐个等超时。
                    // 未尝试计数要按<b>整组</b>算：脚本是一条命令，失败即本组一个键都没尝试成功，
                    // 因此未尝试 = 剩余全部键（含本组），不是"剩余减一"（那只对逐键路径成立）。
                    RedisDegradation.record(RedisDegradation.L139_RENEW_KEY, ex);
                    int notAttempted = total - attempted;
                    recordNotAttempted(notAttempted);
                    if (LogSampling.canAcquire("same-slot-renew-connection")) {
                        log.warn("same-slot renew hit a connection error runId={} keys={} (skipping timeout waits for the remaining {} keys)", runId,
                                CollectionUtils.size(group), notAttempted, ex);
                    }
                    return;
                }
            }
            for (int i = 0; i < CollectionUtils.size(group); i++) {
                String key = group.get(i);
                try {
                    this.redis.expire(key, ttl);
                } catch (Exception ex) {
                    // 单键失败只影响该键；其余键照常续期（长挂起卡的后台数据不能因一次抖动整面过期）
                    RedisDegradation.record(RedisDegradation.L139_RENEW_KEY, ex);
                    if (isConnectionFailure(ex)) {
                        recordNotAttempted(total - attempted - 1);
                        if (LogSampling.canAcquire("renew-key-connection")) {
                            log.warn("renew hit a connection error runId={} key={} (skipping "
                                            + "individual timeout waits for the remaining {} keys)", runId, key,
                                    total - attempted - 1, ex);
                        }
                        return;
                    }
                    if (LogSampling.canAcquire("renew-key-failure")) {
                        log.warn("renew key failed runId={} key={} (continuing with other keys)", runId, key, ex);
                    }
                }
                attempted++;
            }
        }
    }

    /**
     * 按 hash tag 把键分组（同 tag = 同槽，可合进一条多键脚本）。
     *
     * <p><b>不带 tag 的键各自成组</b>：Cluster 按整键 CRC16 分槽，两个无 tag 的键是否同槽不可预知；
     * 把整键当组名（而不是"无 tag 归一组"）保证它们永远走单键命令 —— 宁可多一次往返，
     * 也不要一条可能被 {@code CROSSSLOT} 整条拒绝的脚本。组顺序 = 首次出现顺序（与登记表一致）。
     */
    private static List<List<String>> groupBySlot(List<String> keys) {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (String key : keys) {
            groups.computeIfAbsent(slotOf(key), ignored -> new ArrayList<>()).add(key);
        }
        return new ArrayList<>(groups.values());
    }

    /**
     * 键的槽标识：有 {@code {...}} hash tag 取 tag，否则取整键（⇒ 无 tag 的键恒自成一槽）。
     */
    private static String slotOf(String key) {
        int open = Strings.CS.indexOf(key, "{");
        if (open < 0) {
            return key;
        }
        int close = Strings.CS.indexOf(key, "}", open + 1);
        return close <= open + 1 ? key : StringUtils.substring(key, open + 1, close);
    }

    /**
     * 同槽批量续期（一条脚本 = 一次往返）。
     *
     * @return {@code true} = 脚本已执行（逐位结果已按 L-139 计数）；{@code false} = 脚本面不可用，
     * 调用方退回逐键 {@code EXPIRE}（语义不变，只多 RTT）
     * @throws RuntimeException 连接类失败（调用方据此立即收手）；其它异常已折成"不可用"
     */
    private boolean isRenewSameSlot(List<String> keys, Duration ttl) {
        String statuses;
        try {
            statuses = this.redis.execute(RENEW_SAME_SLOT_SCRIPT, keys, String.valueOf(ttl.toMillis()));
        } catch (RuntimeException ex) {
            if (isConnectionFailure(ex)) {
                throw ex;
            }
            if (LogSampling.canAcquire("same-slot-renew-script-unavailable")) {
                log.warn("same-slot renew script unavailable (falling back to per-key EXPIRE) keys={}",
                        CollectionUtils.size(keys), ex);
            }
            return false;
        }
        if (statuses == null) {
            // 替身/包装层没有真的执行脚本（返回 null）：退回逐键，保持原有可观测形态
            return false;
        }
        String[] parts = statuses.split(",", -1);
        if (ArrayUtils.getLength(parts) != CollectionUtils.size(keys)) {
            return false;
        }
        for (int i = 0; i < ArrayUtils.getLength(parts); i++) {
            if (Objects.equals("-1", StringUtils.trim(parts[i]))) {
                // 单键失败已在脚本内隔离（pcall）：只计数，其余键的续期不受影响
                RedisDegradation.record(RedisDegradation.L139_RENEW_KEY);
                if (LogSampling.canAcquire("renew-key-isolated-failure")) {
                    log.warn("renew key failed (isolated within same-slot batch) key={}", keys.get(i));
                }
            }
        }
        return true;
    }

    /**
     * 连接收手后把剩余键计为"未尝试"（与 L-139 的逐键口径一致：不静默丢失）。
     */
    private static void recordNotAttempted(int skipped) {
        for (int i = 0; i < skipped; i++) {
            RedisDegradation.record(RedisDegradation.L139_RENEW_NOT_ATTEMPTED);
        }
    }

    // ── 挂起态的读侧续期唯一入口（B23L1 批②a / 方案第 10 条） ────────────────

    /**
     * 明确用户读/决策入口的续期方法（设计稿 §2.2 "挂起态 TTL 续期改由读侧触发"）。
     * 后台恢复扫描、压缩与心跳不得调用本方法冒充用户活动。
     *
     * <p>批②b 起挂起线程不再被假设一定活着（挂起在 A、读取/决策落在 B），因此"谁养着卡的后台数据"
     * 从"挂起线程的心跳"改为"任何实例的用户读/决策都 touch 一次"。本方法自带<b>终态判据</b>：
     * 快照不存在或已终态 ⇒ <b>不续期</b>（读侧不得把已收尾/已删除的轮重新养出孤儿键），返回 false。
     *
     * <p>续期面 = 心跳同款的八类键（{@link #renewSuspensionTtl}，本体不动）+ 读侧追加的五键
     * （{@code ai:req} / {@code ai:decided} / {@code ai:fence:run} / 取号计数器 / {@code ai:cancel}）
     * + session → current 索引：req 位若先于待决条目过期，
     * 刷新恢复会拿不到卡（L0 修复的那个洞会换个形式复发）。
     *
     * @return true = 已续期或处于有效节流窗口；false = 缺失/终态或续期失败
     */
    public boolean touchActiveRun(String runId) {
        if (runId == null) {
            return false;
        }
        RunSnapshot snapshot;
        try {
            snapshot = get(runId);
        } catch (Exception ex) {
            if (LogSampling.canAcquire("read-side-renew-snapshot")) {
                log.warn("read-side renew snapshot missing runId={}", runId, ex);
            }
            return false;
        }
        return touchActiveRun(snapshot);
    }

    /**
     * 只续当前非终态 run 已存在的索引 member；三个键各自独立，失败互不影响。
     */
    private void renewActiveRunIndexes(RunSnapshot snapshot) {
        String runId = snapshot.getRunId();
        long tenantId = snapshot.getTenantId();
        long userId = snapshot.getUserId();
        if (!TenantKeyScope.hasIdentity(tenantId, userId)) {
            return;
        }
        Duration ttl = ttlFor(runId);
        String member = RunKeyScope.indexMember(tenantId, userId, runId);
        renewZsetIndexMember("global-recovery", RECOVERY_DUE_INDEX, member, runId, ttl);
        renewZsetIndexMember("identity-recovery", identityRecoveryDueKey(tenantId, userId), runId, runId, ttl);
        renewZsetIndexMember("run-list", runListIndexKey(tenantId, userId), runId, runId, ttl);
    }

    private void renewZsetIndexMember(String index, String key, String member, String runId, Duration ttl) {
        try {
            this.redis.execute(ZSET_MEMBER_PEXPIRE_SCRIPT, List.of(key), member, String.valueOf(ttl.toMillis()));
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("run-index-member-renew")) {
                log.warn("run index member renew failed index={} runId={}", index, runId, ex);
            }
        }
    }

    /**
     * 读侧续期的省一次读重载（调用方刚从 Redis 读到快照）。
     *
     * <p><b>I5：业务活动锚点只在 {@code SUSPENDED} 时刷新。</b>读侧 touch 证明"还有人管这一轮"
     * 只对<b>等人</b>成立（{@code /runs/current}、决策、重挂都是 park 期的正常动作）。
     * {@code RUNNING} 轮的活证只能是它自己的业务帧/心跳；让读侧也刷新锚点，等于把"卡死的 RUNNING 轮"
     * 越读越年轻 —— 僵尸判定（{@link com.example.configmgr.ai.config.AiProperties.Resume#getZombieAge()}）
     * 永远等不到接管，跨实例的双驱动防线被读流量绕过。TTL 续期不受影响（读侧仍养着挂起数据）。
     */
    public boolean touchActiveRun(RunSnapshot snapshot) {
        if (snapshot == null || snapshot.getRunId() == null) {
            return false;
        }
        if (RunSnapshot.isTerminal(snapshot.getStatus())) {
            return false;
        }
        String runId = snapshot.getRunId();
        renewActiveRunIndexes(snapshot);
        // 会话→run 索引（销毁发现面）也随用户读侧 touch 续期：只续 session:current 不够 —— 索引才是
        // 枚举入口，先过期就会让"卡还在、销毁时看不见这一轮"。身份取记录身份。
        renewSessionRunsIndex(snapshot.getSessionId(), runId, snapshot.getTenantId(), snapshot.getUserId());
        renewSuspensionTtl(runId);
        renewSessionCurrent(snapshot.getSessionId(), runId);
        Duration ttl = ttlFor(runId);
        // 停止闭环：clientRequestId 映射与取消墓碑与会话同寿（单键 EXPIRE；身份取记录身份）。
        if (StringUtils.isNotBlank(snapshot.getSessionId())) {
            try {
                this.redis.expire(TenantKeyScope.scoped(ClientRequestRegistry.KEY_PREFIX, snapshot.getTenantId(),
                        snapshot.getUserId(), snapshot.getSessionId()), ttl);
            } catch (RuntimeException ex) {
                if (LogSampling.canAcquire("stop-closure-mapping-renew")) {
                    log.warn("stop-closure mapping renew failed runId={} (read-side renew unaffected)", runId, ex);
                }
            }
        }
        // 契约位 / 决策 guard / fence / 取消信号（超时面治理批① 第 11 项：取键走登记表）。
        // I-3 起单键失败已在 renew 内隔离，这里不再需要整面 try/catch。
        renew(runId, ttl, Renewal.READ);
        // 读侧 touch 也是"还有人管这一轮"的证据（人工等待 park 批）：会话门判死（RunLiveness）
        // 不得只看自写心跳/空 emitter；有人在读（/runs/current、决策、重挂）就刷新业务活动锚点。
        // 注意写的是 <b>ai:activity</b>（业务活动锚点）而不是 ai:beat —— 后者只证明进程活着；
        // 而且只对 SUSPENDED 写（I5）：RUNNING 轮的活动证据只能来自它自己的业务帧/心跳。
        if (Objects.equals(RunSnapshot.SUSPENDED, snapshot.getStatus())) {
            touchBusinessActivity(runId, System.currentTimeMillis());
        }
        return true;
    }

    // ── 决策 guard / WAL（B23L1 批②a 建设施；ConfirmGate 接入归批②b） ────────

    /**
     * 一次判定的结论：{@code won} = 本条由本次调用抢到；{@code recorded} = guard 里现在的值。
     */
    public record DecisionClaim(boolean won, String recorded) {
    }

    /**
     * 抢一条决策（{@code ai:decided:<runId>} 的 {@code HSETNX}）。
     *
     * <p>两层用途：
     * <ul>
     * <li><b>guard</b>：多实例同时收到同一张卡的两个决策（双击 / 重发 / 双页签）时，只有一次能落库 ——
     * {@code won=false} 的一方读 {@code recorded} 就知道"已经有结论了"，按幂等拒绝；</li>
     * <li><b>WAL</b>：先写 guard、再改待决条目。进程死在两步之间时，条目仍是 {@code PENDING}，
     * 但读侧可据 {@link #decidedStatus} 把结论收敛出来（"决策已落、回执未走完"）。</li>
     * </ul>
     *
     * <p>不做 Lua：单条 {@code HSETNX} 本身就是原子的，额外脚本只会多一次往返（方案第 6 条）。
     *
     * @param status 决策后的条目状态（{@link PendingToolCall#APPROVED} / {@code REJECTED} / ...）
     */
    public DecisionClaim tryRecordDecision(String runId, String toolCallId, String status) {
        markRecoveryDueForStateWrite(runId);
        String value = status + "|" + System.currentTimeMillis() + "|" + this.instanceId;
        try {
            Boolean first = this.redis.opsForHash().putIfAbsent(decidedKey(runId), toolCallId, value);
            this.redis.expire(decidedKey(runId), ttlFor(runId));
            if (BooleanUtils.isTrue(first)) {
                return new DecisionClaim(true, value);
            }
            Object current = this.redis.opsForHash().get(decidedKey(runId), toolCallId);
            return new DecisionClaim(false, Objects.toString(current, null));
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to write decision guard " + toolCallId, ex);
        }
    }

    /**
     * 原子写入决策 guard 与完整条目；原条目必须仍为 PENDING 且没有执行证据。
     */
    public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending) {
        return applyDecision(runId, pending, "");
    }

    /**
     * 组合写门决策：claim 丢失/不可用时 Java 预检 + 同槽 Lua claim 校验双拒写。
     */
    public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending, ClaimToken claim) {
        return applyDecision(runId, pending, "", 0L, null, null, claim);
    }

    /**
     * 修补"另一实例已落决策 guard、本实例条目仍为 PENDING"的 WAL 半状态；
     * 正常新决策走 {@link #tryApplyDecision}，不走此口。
     */
    public DecisionClaim tryRepairDecision(String runId, PendingToolCall pending, String expectedGuard) {
        return tryRepairDecision(runId, pending, expectedGuard, null);
    }

    /**
     * 组合写门 WAL 修补：显式 claim 优先于执行上下文，缺失/失配时失败关闭（返回未胜出且无 guard）。
     */
    public DecisionClaim tryRepairDecision(String runId, PendingToolCall pending, String expectedGuard,
                                           ClaimToken claim) {
        if (StringUtils.isBlank(expectedGuard)) {
            return new DecisionClaim(false, null);
        }
        return applyDecision(runId, pending, expectedGuard, 0L, null, null, claim);
    }

    /**
     * 认领者交回前端结果（沿用执行上下文解析 claim；决策路径应使用显式 claim 的重载）。
     */
    public DecisionClaim tryApplyClaimedFrontendResult(String runId, PendingToolCall pending, String claimantId,
                                                       String executionToken) {
        return tryApplyClaimedFrontendResult(runId, pending, claimantId, executionToken, null);
    }

    /**
     * 认领者交回前端结果：claim-aware 决策写口（同一 {@code DECIDE_PENDING} 脚本与 decided guard）。
     *
     * <p>与 {@link #tryApplyDecision} 的唯一差别是把本次请求的认领三元组（条目的 {@code claimedEpoch}
     * + claimantId + executionToken）带进脚本，让"认领后交回结果"可以绕过 claim 证据判定；豁免
     * 只对 {@code FRONTEND_RESULT} 且 claim 值/条目字段/未结算状态全部精确匹配时成立。
     * 人工审批、拒绝、超时、取消、重复决策与未认领结果仍走原证据保护。
     *
     * <p>即便走认领豁免，{@code claim} 仍必须真实有效：Java 侧组合写门与同槽 Lua 的
     * {@code CLAIM_GATE} 都会用同一期望值复核，缺失/失配失败关闭。
     *
     * @param runId          run 作用域
     * @param pending        本次要写的完整条目（状态已是 FRONTEND_RESULT，认领字段来自认领写入）
     * @param claimantId     本次请求的页签标识（必须等于条目与 claim 值里的认领者）
     * @param executionToken 本次请求的执行令牌（必须等于条目与 claim 值里的令牌）
     * @param claim          本次决策持有的会话 claim
     */
    public DecisionClaim tryApplyClaimedFrontendResult(String runId, PendingToolCall pending, String claimantId,
                                                       String executionToken, ClaimToken claim) {
        return applyDecision(runId, pending, "", pending.getClaimedEpoch(), claimantId, executionToken, claim);
    }

    private DecisionClaim applyDecision(String runId, PendingToolCall pending, String expectedGuard) {
        return applyDecision(runId, pending, expectedGuard, 0L, null, null, null);
    }

    private DecisionClaim applyDecision(String runId, PendingToolCall pending, String expectedGuard,
                                        long expectedClaimedEpoch, String claimantId, String executionToken) {
        return applyDecision(runId, pending, expectedGuard, expectedClaimedEpoch, claimantId, executionToken, null);
    }

    private DecisionClaim applyDecision(String runId, PendingToolCall pending, String expectedGuard,
                                        long expectedClaimedEpoch, String claimantId, String executionToken,
                                        ClaimToken claim) {
        ClaimToken effectiveClaim = resolveClaimToken(runId, claim);
        if (effectiveClaim != null && !isClaimWritePermitted(runId, effectiveClaim, "pending decision")) {
            return new DecisionClaim(false, null);
        }
        markRecoveryDueForStateWrite(runId);
        String value = pending.getStatus() + "|" + System.currentTimeMillis() + "|" + this.instanceId;
        try {
            List<?> result = this.redis.execute(DECIDE_PENDING_SCRIPT,
                    List.of(pendingKey(runId), decidedKey(runId), claimKey(runId), claimKeyForRun(runId)),
                    pending.getToolCallId(),
                    AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending), value, String.valueOf(ttlFor(runId).toMillis()),
                    expectedGuard, expectedClaimedEpoch <= 0L ? "" : String.valueOf(expectedClaimedEpoch),
                    StringUtils.defaultString(claimantId), StringUtils.defaultString(executionToken),
                    claimExpected(effectiveClaim));
            if (result == null || CollectionUtils.size(result) < 2) {
                throw new AiStateUnavailableException("Decision script returned null " + pending.getToolCallId());
            }
            String recorded = String.valueOf(result.get(1));
            if (Objects.equals("CLAIM_LOST", recorded)) {
                return new DecisionClaim(false, null);
            }
            return new DecisionClaim(((Number) result.getFirst()).longValue() == 1L,
                    StringUtils.isEmpty(recorded) ? null : recorded);
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AiStateUnavailableException("Failed to atomically write decision " + pending.getToolCallId(), ex);
        }
    }

    /**
     * 决策 guard 原文（{@code <status>|<atMs>|<instanceId>}；null = 未决策）。
     *
     * <p><b>A6 fail-closed</b>：读失败抛异常，不返回 null —— null 在这条链上等于"未决策"，
     * 会把已决的卡重新挂起。读成功且无该 field 才是 null。
     */
    public String decisionOf(String runId, String toolCallId) {
        try {
            Object value = this.redis.opsForHash().get(decidedKey(runId), toolCallId);
            return Objects.toString(value, null);
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A6_DECISION_GUARD_READ, ex);
            log.warn("decision guard read failed runId={} toolCallId={} (fail-closed: must not treat as undecided)", runId,
                    toolCallId, ex);
            throw new AiStateUnavailableException("Failed to read decision guard " + toolCallId, ex);
        }
    }

    /**
     * 决策 guard 里的结论状态（null = 未决策）。
     */
    public String decidedStatus(String runId, String toolCallId) {
        String raw = decisionOf(runId, toolCallId);
        if (raw == null) {
            return null;
        }
        return StringUtils.substringBefore(raw, "|");
    }

    /**
     * 该轮最近一次<b>业务活动</b>的时刻（毫秒）：任何<b>非心跳</b>帧都推进它（R1-09）。
     *
     * <p>
     * 取值 = 两方的<b>较新者</b>：
     * <ol>
     * <li>{@code ai:activity:<runId>} —— 出帧点（{@code SseChatEmitter#emit}）直接写入的活动锚点。
     * 即使事件日志落档失败（Redis 部分可用），只要帧发出去了，这里仍有证据；</li>
     * <li>事件日志 Stream {@code ai:xevents:<runId>} 尾部 {@value #ACTIVITY_TAIL_PROBE} 帧的
     * {@code atMs} —— B23L1 批① 起的生产写口，于是<b>重连/唤醒/跨实例</b>都能看到新业务帧。</li>
     * </ol>
     *
     * <p>
     * <b>心跳不参与</b>：心跳只刷新 {@link #lastBeatAtMs(String)}。把心跳算成业务活动会让
     * "进程还在心跳、业务已经卡死"的轮永远年轻，僵尸接管失效（心跳掩盖卡死）。
     *
     * <p>
     * 尾部取多条而不是只取最后一条，是为了容忍轻微钟漂与并发落档顺序。
     * 两者都没有（或帧没有 atMs）返回 0，调用方据此回落到快照的 {@code updatedAtMs}。
     *
     * <p>
     * <b>时钟域（M-2）</b>：{@code atMs} 是出帧节点的墙钟，判死用的是本节点 {@code now}。
     * 跨节点负偏会让活轮提前"超龄"，因此多实例部署必须保证 NTP 同步，偏差应远小于
     * {@code app.ai.resume.zombie-margin}。
     */
    public long lastActivityAtMs(String runId) {
        return Math.max(activityAnchorAtMs(runId), streamActivityTailAtMs(runId));
    }

    /**
     * 僵尸判定阈值（{@code app.ai.resume.zombie-age} 毫秒）：恢复接管入口只读该配置值。
     */
    public long resumeZombieAgeMs() {
        if (this.properties == null || this.properties.getResume() == null
                || this.properties.getResume().getZombieAge() == null) {
            return 0L;
        }
        return this.properties.getResume().getZombieAge().toMillis();
    }

    /**
     * 该轮最近一次<b>任何活动</b>（业务帧或心跳）的时刻（毫秒）。
     *
     * <p>
     * 语义 = {@link #lastActivityAtMs(String)}（业务前进）与 {@link #lastBeatAtMs(String)}
     * （进程还活着）的较新者。用于"这一轮是否还有人管"的会话门判定（{@code RunLiveness}）——
     * 心跳能让挂起等人的轮保持"活着"，<b>但不能</b>作为僵尸接管的业务活动依据；僵尸判据只读
     * {@link #lastActivityAtMs(String)}。
     */
    public long lastEventAtMs(String runId) {
        return Math.max(lastActivityAtMs(runId), lastBeatAtMs(runId));
    }

    /**
     * 业务活动锚点键名（{@code ai:activity:<tenantId>:<userId>:<runId>}；诊断/取证可直读）。
     */
    public String activityKey(String runId) {
        return TenantKeyScope.scoped(ACTIVITY_PREFIX, runId);
    }

    /**
     * {@code ai:activity} 的当前值（无键/坏值 0）。
     */
    private long activityAnchorAtMs(String runId) {
        try {
            String raw = this.redis.opsForValue().get(activityKey(runId));
            return Long.parseLong(ObjectUtils.getIfNull(raw, "0"));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("business-activity-anchor-read")) {
                log.warn("business activity anchor read failed runId={}", runId, ex);
            }
            return 0L;
        }
    }

    /**
     * 事件日志 Stream 尾部的最大业务帧时刻（一次 {@code XREVRANGE COUNT n}）。
     */
    private long streamActivityTailAtMs(String runId) {
        try {
            byte[] key = xeventsKey(runId).getBytes(StandardCharsets.UTF_8);
            Long max = this.redis.execute((RedisCallback<Long>) connection -> {
                List<ByteRecord> records = connection.streamCommands().xRevRange(key, Range.unbounded(),
                        Limit.limit().count(ACTIVITY_TAIL_PROBE));
                if (CollectionUtils.isEmpty(records)) {
                    return 0L;
                }
                long result = 0L;
                for (ByteRecord record : records) {
                    result = Math.max(result, businessFrameAtMs(frameFieldOf(record)));
                }
                return result;
            });
            return ObjectUtils.getIfNull(max, 0L);
        } catch (Exception ex) {
            // 读失败 ≠ 没有活动：调用方还会看业务活动锚点键，这里按 0 容错。
            if (LogSampling.canAcquire("event-log-tail-activity-read")) {
                log.warn("event log tail activity time read failed runId={}", runId, ex);
            }
            return 0L;
        }
    }

    /**
     * 一帧的 {@code atMs}；心跳帧返回 0（业务活动锚点必须排除心跳）。
     */
    private long businessFrameAtMs(byte[] raw) {
        if (raw == null) {
            return 0L;
        }
        try {
            JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(raw);
            if (Objects.equals(HEARTBEAT_TYPE, node.path("type").asText())) {
                return 0L;
            }
            JsonNode atMs = node.get("atMs");
            return atMs == null ? 0L : atMs.asLong();
        } catch (Exception ex) {
            if (LogSampling.canAcquire("business-frame-at-ms-corrupt")) {
                log.warn("business frame atMs read failed bytes={} (treated as 0)", ArrayUtils.getLength(raw), ex);
            }
            return 0L;
        }
    }

    /**
     * Stream 记录里的 {@code frame} 字段原文（字段缺失返回 null）。
     */
    private static byte[] frameFieldOf(ByteRecord record) {
        for (Map.Entry<byte[], byte[]> entry : record.getValue().entrySet()) {
            if (Objects.equals("frame", org.apache.commons.codec.binary.StringUtils.newStringUtf8(entry.getKey()))) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * 心跳活动戳的时刻（无则 0）。
     *
     * <p>只由心跳帧（以及作为"任何活动"兜底的写口）刷新，<b>不</b>代表业务前进。
     */
    public long lastBeatAtMs(String runId) {
        try {
            String raw = this.redis.opsForValue().get(beatKey(runId));
            return Long.parseLong(ObjectUtils.getIfNull(raw, "0"));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("last-beat-read-failed")) {
                log.warn("last beat read failed runId={} (reported as 0)", runId, ex);
            }
            return 0L;
        }
    }


    // ── TTL（滑动续期：活跃即续，无绝对上限） ─────────────────────────────────────

    /**
     * 该轮运行态键（{@code ai:run:<runId>}）的<b>权威剩余毫秒</b>（AR-10：26h 只可见化）。
     *
     * <p>
     * <b>只读</b>：{@code PTTL} 不改该键、不续期、不延长、不缩短 —— AR-10 第 2 条禁止"顺手加续期"。
     * 值直接取自 Redis 对本键的到期判定，因此前端展示剩余时长时<b>不必</b>再用
     * {@code app.ai.session-ttl} 常量自算另一套时间（"两套到期时间"是明令禁止的口径）。
     *
     * <p>
     * 只问快照键：它与会话/待决条目/归档同寿，是"这一轮还在不在"的寿命锚点。
     *
     * @return 剩余毫秒（&gt;0）；键不存在 / 无过期（-1）/ 读失败 ⇒ {@code null}。
     * {@code null} 是"未知"，调用方不得折算成 0 或某个默认 26h。
     */
    public Long runKeyTtlRemainingMs(String runId) {
        if (StringUtils.isEmpty(runId)) {
            return null;
        }
        try {
            Long remaining = this.redis.getExpire(runKey(runId), TimeUnit.MILLISECONDS);
            return remaining != null && remaining > 0L ? remaining : null;
        } catch (Exception ex) {
            // 可见性失败不该把整页打成 500：返回未知，由前端按"不显示时间"处理
            if (LogSampling.canAcquire("snapshot-remaining-ttl-read")) {
                log.warn("snapshot remaining TTL read failed runId={}", runId, ex);
            }
            return null;
        }
    }

    /**
     * 本次写入/续期应使用的 TTL：<b>整额会话内容 TTL（口子 + 固定 2h，默认 26h）</b>。
     *
     * <p>滑动续期：每一次写键（业务帧、心跳、台账、待决条目、
     * 序号、轮快照）都把该键重新养满一个 TTL —— 挂起等待期间的心跳按约 60s 的资源档续期 run 键，
     * 于是"会话活着，卡的后台数据就活着"。
     * <b>不再有"创建时刻 + session-ttl"的绝对封顶</b>：那张 240s 的确认卡可以一直挂着，
     * 它的外置态不会被 6h 的创建时刻封顶掐断。整条会话的寿命由会话记忆键自己的滑动 TTL 承载。
     */
    private Duration ttlFor(String runId) {
        return this.properties.getEffectiveSessionContentTtl();
    }

    // ── 上下文计量与压缩的三个键族（上下文统计与压缩专项批①） ──────────────────────

    /**
     * {@code ai:ctx:<tenantId>:<userId>:<sessionId>} —— 会话上下文真值（HASH，字段见 {@code ContextState#toFields}）。
     */
    public String contextKey(String sessionId) {
        return TenantKeyScope.scoped(CONTEXT_PREFIX, sessionId);
    }

    /**
     * {@code ai:ctx:ledger:<tenantId>:<userId>:<sessionId>} —— 压缩事件台账（LIST，新→旧）。
     */
    public String contextLedgerKey(String sessionId) {
        return TenantKeyScope.scoped(CONTEXT_LEDGER_PREFIX, sessionId);
    }

    /**
     * 追加安全事件台账（防护批③ B3-7；{@code ai:safety:<sessionId>}，LPUSH + LTRIM 20 + 同会话 TTL）。
     *
     * <p>
     * 与上下文台账的写入口径一致（新→旧、截断到 {@value #SAFETY_LEDGER_MAX} 条），
     * 但失败<b>不抛</b>：安全台账是观测面，Redis 抖动不该让已经在跑的一轮失败
     * （缺一条审计好过整个请求 500）。
     */
    public void appendSafetyEvent(String sessionId, Map<String, Object> event) {
        if (StringUtils.isBlank(sessionId) || event == null) {
            return;
        }
        String key = TenantKeyScope.scoped(SAFETY_PREFIX, sessionId);
        try {
            Long stored = this.redis.execute(APPEND_SAFETY_EVENT_SCRIPT, List.of(key),
                    AiJsonUtils.OBJECT_MAPPER.writeValueAsString(event),
                    String.valueOf(SAFETY_LEDGER_MAX),
                    String.valueOf(this.properties.getEffectiveSessionContentTtl().toMillis()));
            if (stored == null) {
                throw new IllegalStateException("Safety ledger append was not acknowledged");
            }
        } catch (Exception ex) {
            log.warn("safety ledger append failed sessionId={} (turn unaffected)", sessionId, ex);
        }
    }

    /**
     * 读安全台账（新→旧，最多 {@value #SAFETY_LEDGER_MAX} 条；Redis 抖动按空台账）。
     */
    public List<Map<String, Object>> safetyLedger(String sessionId) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (StringUtils.isBlank(sessionId)) {
            return out;
        }
        try {
            List<String> raw = this.redis.opsForList()
                    .range(TenantKeyScope.scoped(SAFETY_PREFIX, sessionId), 0, SAFETY_LEDGER_MAX - 1);
            if (raw == null) {
                return out;
            }
            for (String item : raw) {
                out.add(AiJsonUtils.OBJECT_MAPPER.readValue(item, new TypeReference<Map<String, Object>>() {
                }));
            }
        } catch (Exception ex) {
            log.warn("safety ledger read failed sessionId={} (treating as empty)", sessionId, ex);
        }
        return out;
    }

    /**
     * {@code ai:ctx:events:<tenantId>:<userId>:<sessionId>} —— 已提交压缩事实（LIST，新→旧）。
     */
    public String contextEventsKey(String sessionId) {
        return TenantKeyScope.scoped(CONTEXT_EVENTS_PREFIX, sessionId);
    }

}
