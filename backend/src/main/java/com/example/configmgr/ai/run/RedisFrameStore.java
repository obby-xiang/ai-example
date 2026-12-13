package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.example.configmgr.ai.config.AiJsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.ByteRecord;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.lang.NonNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 事件日志的 Redis Stream 实现（B23L1 批① / 设计稿 §2.1）——<b>生产唯一实现</b>，
 * 单实例与多实例同一份代码。
 *
 * <h2>键族</h2>
 * <p>各族键名都带 run 会话槽 {@code {c:<escaped-cid>}} hash tag
 * （{@code <prefix>{c:<escaped-cid>}:<runId>}，见 {@link RunStore#runScopedKey(String, String)}）：
 * 它们与快照/台账等同属 {@code deleteRun} 的
 * "一轮 16 键"，同 tag 才能让轮次回收是一条原子 {@code DEL}。下列键形为可读性省去 tag。</p>
 * <ul>
 * <li>{@code ai:xevents:<runId>} Stream —— 帧事件日志：{@code XADD key MAXLEN ~ <窗口> <seq>-0
 * seq <n> frame <json>}（近似裁剪；<b>窗口 = min(条数窗口 {@link #STREAM_WINDOW}, 字节预算推导的等效窗口)</b>，
 * 见 {@link #windowForPayload(long)}；<b>entry ID = {@code seq}-0</b>），
 * 字段 {@code seq} + {@code frame}（帧 JSON 原文，已含截断结果，与实时投递同一份）；
 * 每次追加后 {@code EXPIRE}= 会话内容 TTL（口子 + 2h 宽限，默认 26h；仅真实读写续期，不保留永久键）；</li>
 * <li>{@code ai:seq:<runId>} STRING —— 业务序号发放口（{@code INCR}，跨实例原子）；
 * 键缺失/过期/降级后恢复时按"已落档末号"自修复抬回（{@code repairRollback}），
 * 保证 26h 后键过期不会让号从 1 重来；</li>
 * <li>{@code ai:xack:<runId>} HASH —— <b>每 run 固定的出帧幂等表</b>（field={@code token}，value={@code seq}，
 * 整表短 TTL {@link #ACK_TTL_SECONDS}，同 tag 同槽；本类只读写这一固定 HASH，不读、不扫、不迁移旧键形）。它让"XADD 成功但回包丢失"的重试能按
 * <b>精确 ID + 本次帧体</b>认出"这一帧已经落档"，而不是靠查表尾猜（表尾已是别人的帧）；</li>
 * <li>{@code ai:xtrim:<runId>} STRING —— <b>真实裁剪低水位</b>（值 = 最近一次 MAXLEN 裁剪后
 * 幸存首条的业务 {@code seq}，<b>只升不降</b>，随会话 TTL；见 {@link #XTRIM_PREFIX}）。
 * 只有原子落档脚本/精确号写口在<b>写前写后比对幸存首条、确实被推高</b>时才写它 ——
 * 因此"跳号、遗留墙钟 ID、从未存在的号"都不会被误报成归档被裁；读侧只按
 * {@code afterSeq + 1 < 低水位} 判截断，老流没有该键就不下结论（不臆测）；</li>
 * </ul>
 *
 * <h2>顺序口径（I-2 收口 + 显式 ID 恒定批）</h2>
 * entry ID 用<b>显式 {@code <seq>-0}</b>，且<b>只可能是显式 ID</b> ⇒ <b>物理序恒等于 seq 序</b>，
 * {@link #readFrom} 因此可以用
 * {@code XRANGE key <afterSeq+1>-0 +}（<b>闭区间</b>，见 {@code streamFramesAbove}）精确取差量
 * （O(差量)，且不依赖"低号帧一定先落"）。<b>不用排他下限 {@code (afterSeq-0}：那是 Redis 6.2 的语法，
 * 目标部署 5.0.14 会直接报错</b>，报错被 catch 折成空 ⇒ 差量读 0 帧。
 *
 * <p><b>号与归档同一拍，落档不再改号</b>。两步式（先 {@code INCR} 取号、落档时表尾已被别的实例越过而改号）
 * 的硬伤是：① 实时流用旧号、回放用新号（交付号 ≠ 归档号）；
 * ② 低号帧只能挤到表尾，游标一旦越过原号，所有已越过它的订阅者就永久缺那一帧。
 * 出帧路径改走 {@link #appendAndAllocateSeq}：<b>一次脚本</b>里完成「按计数器/表尾定最终号 →
 * 追加显式 ID {@code <seq>-0} → 续期 → 幂等标记」，脚本参数里带号占位
 * （{@link #newSeqPlaceholder()}：每次出帧随机的 18 位数字）的前后半段，脚本把它替换成最终号再写 —— 于是
 * <b>分配序 == 归档序 == 交付序</b>，归档字节就是交付字节。
 *
 * <p><b>跳号正常，连续不是保证</b>：{@code seq} 每轮唯一、单调、严格递增，但<b>允许跳号</b>
 * （降级重试、遗留墙钟 ID、失败后重试都会跳）。单实例无竞争时号看起来连续，<b>那只是单实例形态</b>；
 * 单实例 conformance 的 "+1 连续"断言<b>不等于</b>跨实例连续保证。
 *
 * <p><b>显式号写口（{@link #append}）被表尾越过时不再改号</b>：该帧<b>不落档</b>（只续期/幂等命中或 WARN），
 * 因为"归档序严格递增"是唤醒差量读与订阅者游标的前提 —— 未来落档一个更低号的新帧会让所有
 * 已越过该号的读者永久缺帧。
 *
 * <h2>降级</h2>
 * Redis 抖动时：<b>落档失败即不交付</b>（帧留在出帧侧丢弃，WARN + 计数），绝不"先发出去再说" ——
 * 没有归档就没有可交付的顺序事实。取号脚本失败仍降级为进程内单调计数（WARN 一次/轮），
 * 但那个号<b>只服务非出帧调用方</b>，<b>不</b>用于实时交付（出帧只用归档成功的号）。
 * <b>不得</b>在 Redis 不可用时宣称多实例顺序成立。
 *
 * <p><b>容量治理（Redis 容量专项 A）</b>：条数窗口（6000）在单帧 64KB 上界下并不封顶字节，
 * {@code noeviction} 触顶会让所有 AI 写入一起失败。本类按"字节预算 ÷ 本轮观察到的最大帧载荷"
 * 收窄窗口（{@link #windowForPayload(long)}），并把四种情形落到
 * {@link RedisDegradation}：{@code c1.streamByteCap}（窗口被预算收窄，每轮一次）、
 * {@code c1.streamTrimmed}（真实发生 XTRIM，按次）、
 * {@code c1.streamByteFloor}（预算连下限窗口都撑不住）、{@code c1.streamReplayGap}
 * （回放游标早于幸存窗口）。裁剪仍是 {@code MAXLEN ~}/{@code XTRIM '='}，<b>没有</b>引入新命令或按字节裁剪协议；
 * 边界之间的 delta 尾部由 emitter 的阈值检查点驱动同一条 XTRIM（见 {@link #effectiveReplayWindow(String)}）。
 */
@Slf4j
@Component
public class RedisFrameStore implements FrameStore {

    /**
     * 事件日志数据键前缀（设计稿 §3 新增键族）。
     */
    public static final String STREAM_PREFIX = "ai:xevents:";

    /**
     * 事件日志窗口（近似裁剪；B1 登记的容量风险由 Stream 窗口缓解，仍非根治）。
     */
    public static final int STREAM_WINDOW = 6000;

    /**
     * 按字节治理时允许的<b>最窄</b>窗口（条）（Redis 容量专项 A）。
     *
     * <p>取值依据：与实时投递队列的缺省容量
     * ({@link AiProperties.Sse#DEFAULT_DELIVERY_QUEUE_CAPACITY} = 256) 同量级 —— 回放窗口比
     * 一次重连能吸收的实时队列还短，回放就不再承担"补回断连期内容"的职责。
     * 当 {@code byte-budget ÷ 每条上界} 低于本值时，窗口取本值（不再继续收窄），
     * 并计 {@link RedisDegradation#C1_STREAM_BYTE_FLOOR}：<b>保守界兑现不了就必须可见</b>。
     */
    public static final int MIN_WINDOW = 256;

    /**
     * 每条 Stream 记录的<b>固定开销</b>估算（字节；Redis 容量专项 A）。
     *
     * <p>构成：entry ID（22B 文本 + listpack 头）+ 两个字段名 {@code seq}/{@code frame} 的
     * 主条目摊薄 + 整数编码/长度前缀的余量。取 <b>256B</b>（明显大于实测，保守方向 = 多裁而非超预算）。
     *
     * <p>字节预算的等效口径：{@code 有效窗口 × (本轮最大帧载荷 + 本值) ≤ byte-budget}。
     * 除 Stream 自身开销外，Redis 的分配器碎片/keyspace 开销不在内 —— 见
     * {@code AiProperties.Stream#byteBudget} 的取舍段。
     */
    public static final long ENTRY_OVERHEAD_BYTES = 256L;

    /**
     * 末号探测读取的末尾条数（见 {@code streamTailSeq}：升级期残留的自动 ID 记录会打乱物理位次）。
     */
    static final int TAIL_PROBE = 16;

    /**
     * Stream 记录里的两个字段名。
     */
    static final String FIELD_SEQ = "seq";

    static final String FIELD_FRAME = "frame";

    /**
     * 取号脚本的标记（脚本正文第一行的注释；单测替身按它分派语义，正文改动必须同步改替身）。
     */
    static final String SEQ_NEXT_MARK = "AI_SEQ_NEXT";

    /**
     * 取号脚本正文（{@code EVAL}，{@code KEYS} 两键同槽）。
     *
     * <p>两键：{@code [ai:seq, ai:xevents]}（全部带 {@code {c:<escaped-cid>}} hash tag ⇒ 同一槽，
     * Cluster 下多键脚本因此合法）。{@code ARGV}：{@code [session-ttl 秒, 本进程降级号, 末号探测条数, forceRepair]}。
     * 返回 {@code {seq, degraded}}：{@code degraded=1} = 键刚重建/号落后但归档末号读不出
     * （脚本不抬号，调用方 WARN 一次）。
     *
     * <p>为什么"读末号"必须放进脚本：见 {@link #nextSeq(String)} —— 读与写分开时，
     * 并发窗口里交出去的低号会被后来的无条件写覆盖，等于<b>复用已发 seq</b>。
     */
    private static final String SEQ_NEXT_BODY = """
            -- AI_SEQ_NEXT v2: INCR -> (键重建/号落后/强制修复时按归档末号抬号) -> EXPIRE，一次脚本一次往返
            local ttl = tonumber(ARGV[1]) or 1
            local fallbackLast = tonumber(ARGV[2]) or 0
            local probe = tonumber(ARGV[3]) or 16
            local forceRepair = tonumber(ARGV[4]) or 0
            local cur = redis.call('INCR', KEYS[1])
            local degraded = 0
            if cur == 1 or cur <= fallbackLast or forceRepair == 1 then
              local anchor = fallbackLast
              local okStream, entries = pcall(redis.call, 'XREVRANGE', KEYS[2], '+', '-', 'COUNT', probe)
              if okStream and type(entries) == 'table' then
                for i = 1, #entries do
                  local fields = entries[i][2]
                  if type(fields) == 'table' then
                    for j = 1, #fields, 2 do
                      if fields[j] == 'seq' then
                        local v = tonumber(fields[j + 1])
                        if v and v > anchor then anchor = v end
                      end
                    end
                  end
                end
              else
                degraded = 1
              end
              if anchor >= cur then
                cur = redis.call('INCRBY', KEYS[1], anchor + 1 - cur)
              end
            end
            redis.call('EXPIRE', KEYS[1], ttl)
            if degraded == 1 and cur == 1 then
              -- 刚重建的计数器 + 归档末号读不出：这个 1 无法证明未被用过（归档里可能已有 1..N）。
              -- 不交出去：返回 0，调用方带 forceRepair 重试或走进程内降级计数（绝不发一个"可能是重复"的号）。
              return {0, 1}
            end
            return {cur, degraded}
            """;

    /**
     * 取号脚本（结果 = 两元素数组，故结果类型是 {@code List}）。
     */
    private static final RedisScript<List> SEQ_NEXT_SCRIPT = seqNextScript();

    /**
     * 号占位的<b>位宽</b>（数字位数）：18 位，恒 ≥ 任何真实号（当前最大是遗留墙钟 ID ≈13 位，
     * 计数器号更短）⇒ 在占位下做的截断/序列化是<b>保守</b>的，最终号只会更窄，绝不超过单帧上限。
     */
    static final int SEQ_PLACEHOLDER_DIGITS = 18;

    /**
     * 号占位下界（含）：18 位十进制数的最小值。
     */
    private static final long SEQ_PLACEHOLDER_MIN = 100_000_000_000_000_000L;

    /**
     * 号占位：<b>每次出帧随机</b>的 18 位数字（见 {@link #newSeqPlaceholder()}）。
     */
    static long newSeqPlaceholder() {
        // 随机而不是常量：占位只需"在本次负载里唯一"。常量（旧口径是 Long.MAX_VALUE）
        // 会被帧体里任何一处同值/同串（嵌套 seq 字段、工具参数投影）撞上，逼出"非原子退化"。
        return ThreadLocalRandom.current().nextLong(SEQ_PLACEHOLDER_MIN, 1_000_000_000_000_000_000L);
    }

    /**
     * 原子落档脚本的标记（单测替身按它分派语义，正文改动必须同步改替身）。
     */
    static final String APPEND_MARK = "AI_FRAME_APPEND";

    /**
     * 幂等标记键前缀（{@code ai:xack:<tag>}；同槽，短 TTL）。
     */
    static final String ACK_PREFIX = "ai:xack:";

    /**
     * <b>归档裁剪低水位</b>键前缀（{@code ai:xtrim:<runId>}，同槽）：值 = 最近一次真实裁剪后
     * 幸存的<b>首条序号</b>，只升不降，随会话 TTL。
     *
     * <p>它不是"末号/窗口大小"的派生值，而是<b>事实记录</b>：只有原子落档脚本在 XADD 前后
     * 观察到"幸存首条被推高"（= MAXLEN 真的丢了条目）时才写入。读侧据此判定
     * {@code afterSeq + 1 < 低水位} 为截断 —— 于是<b>跳号、遗留墙钟 ID、从未存在的号</b>
     * 都不会被误报成"归档被裁"（那是要消灭的误报）。老流没有该键 ⇒ 不臆测。
     */
    static final String XTRIM_PREFIX = "ai:xtrim:";

    /**
     * 幂等 HASH 的存活时长（秒）：只需覆盖"最近出帧的重试窗口"（秒级），
     * 每 run 固定一把，不随会话 TTL 长期留存。
     */
    static final long ACK_TTL_SECONDS = 120L;

    /**
     * <b>原子落档脚本</b>（{@code EVAL}；{@code KEYS} <b>九键</b>同槽 —— seq / xevents / ack / xtrim /
     * fence / runstate / run / uisnap / uiver，全部带同一 {@code {c:<escaped-cid>}} hash tag，Cluster 合法）。
     *
     * <p>{@code ARGV}：{@code [session-ttl, 本进程降级号, 末号探测条数, 窗口, forceRepair, 幂等标记 TTL,
     * token, 负载前半段, 负载后半段, expectedEpoch, terminalIdentity, exactSeq, 快照 JSON, 号占位, 快照版本]}。返回
     * {@code {seq, degraded, idempotent, outcome, archivedBody}}。同逻辑终帧返回已胜出的序号与原文；
     * 异终帧与终后普通帧也携带 winner 序号和原文，但不写新记录。{@code exactSeq=0} 为分配序号写口，
     * 大于 0 为显式 seq 写口；两种写口共用同一终局门和 fence。
     *
     * <p><b>一次脚本里完成六件事</b>（顺序不可拆）：
     * <ol>
     * <li><b>fence</b>：在取号、归档与调用方扇出之前拒绝旧 epoch；显式 seq 写口通过带 expectedEpoch 的
     *     overload 传入调用方实际持有的写权限，不从快照借取权限。旧 API 只接受 runEpoch=0 且 fence=0
     *     的 lease-less 快照；无快照、坏快照、缺 status/runEpoch 或 fence 已越过均失败关闭；</li>
     * <li><b>幂等判定</b>：同 token 按精确 ID 与帧体验证未知回包，不靠表尾猜测；显式 seq 同号同原文
     *     也在此一步幂等返回；</li>
     * <li><b>终局门</b>：读取并解析归档末帧。同一 run 已有终帧时，同逻辑终帧幂等回执、异终帧冲突、
     *     普通帧拒绝；RUNNING/SUSPENDED 或更大 epoch 均不得越过。末帧损坏或读取失败均失败关闭。
     *     快照终态本身不封写，以保留先写快照再发段末/终帧的既有顺序；</li>
     * <li><b>定最终号</b>：{@code INCR}（跨实例唯一）+ 单调保险与归档末号重锚（只抬不压）；</li>
     * <li><b>归档</b>：把号替换进负载后 {@code XADD MAXLEN ~ 窗口 <seq>-0}，并落幂等标记、续期；</li>
     * <li><b>拒绝不可证的号</b>：末号读不出且计数器刚重建时返回 0（调用方带 forceRepair 重试）。</li>
     * </ol>
     *
     * <p><b>为什么必须在脚本里</b>：Redis 串行执行脚本 ⇒ "定号"与"归档"之间没有别的实例能插入，
     * 于是<b>分配序 == 归档序</b>：不会出现"取了 5 号却只能落到 7 号"，也就不会出现"低号帧后到、
     * 被所有已越过它的游标永久跳过"。XADD 自身还会兜底拒绝"ID ≤ 表尾"，所以即便降级也不会乱序。
     */
    private static final String APPEND_BODY = """
            -- AI_FRAME_APPEND v5: caller fence/token -> 精确号/末帧门 -> allocate-or-exact XADD+ack+TTL，同一原子段
            local ttl = tonumber(ARGV[1]) or 1
            local fallbackLast = tonumber(ARGV[2]) or 0
            local probe = tonumber(ARGV[3]) or 16
            local window = tonumber(ARGV[4]) or 6000
            local forceRepair = tonumber(ARGV[5]) or 0
            local ackTtl = tonumber(ARGV[6]) or 120
            local token = ARGV[7]
            local head = ARGV[8]
            local tail = ARGV[9]
            local expectedEpoch = tonumber(ARGV[10]) or 0
            local incomingTerminal = ARGV[11]
            local exactSeq = tonumber(ARGV[12]) or 0
            local snapJson = ARGV[13] or ''
            local snapPlaceholder = ARGV[14] or ''
            local candVer = tonumber(ARGV[15]) or 0
            local expectPlaceholders = tonumber(ARGV[16]) or 0
            local fence = tonumber(redis.call('GET', KEYS[5]) or '0') or 0
            if exactSeq > 0 then
              local snapshotJson = redis.call('GET', KEYS[7])
              if not snapshotJson then
                return {0, 1, 0, 'STATE_UNAVAILABLE', ''}
              end
              local okSnapshot, snapshot = pcall(cjson.decode, snapshotJson)
              if not okSnapshot or type(snapshot) ~= 'table' or type(snapshot.status) ~= 'string'
                  or tonumber(snapshot.runEpoch) == nil then
                return {0, 1, 0, 'STATE_CORRUPT', ''}
              end
              local snapshotEpoch = tonumber(snapshot.runEpoch)
              if expectedEpoch < 0 then
                if snapshotEpoch ~= 0 or fence ~= 0 then
                  return {-1, 0, 0, 'STALE_FENCE', ''}
                end
                expectedEpoch = 0
              end
              if expectedEpoch == 0 and (snapshotEpoch ~= 0 or fence ~= 0) then
                return {-1, 0, 0, 'STALE_FENCE', ''}
              end
              if expectedEpoch > 0 and (fence > expectedEpoch or snapshotEpoch > expectedEpoch) then
                return {-1, 0, 0, 'STALE_FENCE', ''}
              end
            end
            if expectedEpoch > 0 and fence > expectedEpoch then
              return {-1, 0, 0, 'STALE_FENCE', ''}
            end
            local function headSeq()
              local ok, entries = pcall(redis.call, 'XRANGE', KEYS[2], '-', '+', 'COUNT', 1)
              if not ok or type(entries) ~= 'table' or not entries[1] then return nil end
              local fields = entries[1][2]
              if type(fields) == 'table' then
                for j = 1, #fields, 2 do
                  if fields[j] == 'seq' then
                    local v = tonumber(fields[j + 1])
                    if v then return v end
                  end
                end
              end
              return nil
            end
            local function validStringKey(key)
              local t = redis.call('TYPE', key)
              local name = type(t) == 'table' and t['ok'] or t
              return name == 'none' or name == 'string'
            end
            local function restoreKey(key, oldValue, oldTtl)
              if oldValue == nil then
                return pcall(redis.call, 'DEL', key)
              end
              if oldTtl and oldTtl > 0 then
                return pcall(redis.call, 'SET', key, oldValue, 'PX', oldTtl)
              end
              if oldTtl == -1 then
                return pcall(redis.call, 'SET', key, oldValue)
              end
              return pcall(redis.call, 'DEL', key)
            end
            local function writeSnapshot(finalSeq)
              if expectPlaceholders <= 0 or snapPlaceholder == '' then return 1 end
              local seqValue = string.format('%.0f', finalSeq)
              -- 只在 Java 生成的原始 JSON 上做占位号替换：不经 cjson 重编码，
              -- 否则空数组（parts/pending）会被写成对象，字段顺序与数字形状也会漂移。
              local body, replaced = string.gsub(snapJson, snapPlaceholder, seqValue)
              if not body or replaced ~= expectPlaceholders then return 1 end
              local oldSnap = redis.call('GET', KEYS[8])
              local oldSnapTtl = redis.call('PTTL', KEYS[8])
              local oldVer = redis.call('GET', KEYS[9])
              local oldVerTtl = redis.call('PTTL', KEYS[9])
              if not pcall(redis.call, 'SET', KEYS[8], body, 'EX', ttl) then return 1 end
              if not pcall(redis.call, 'SET', KEYS[9], string.format('%.0f', candVer), 'EX', ttl) then
                local snapRestored = restoreKey(KEYS[8], oldSnap, oldSnapTtl)
                local verRestored = restoreKey(KEYS[9], oldVer, oldVerTtl)
                if not snapRestored or not verRestored then return 2 end
                return 1
              end
              return 0
            end
            if snapJson ~= '' and (not validStringKey(KEYS[8]) or not validStringKey(KEYS[9])) then
              return {0, 1, 0, 'SNAPSHOT_STATE_INVALID', '', 0, 0}
            end
            local function terminalIdentity(frame)
              if frame.type == 'done' then
                return frame.cancelled == true and 'done:1' or 'done:0'
              end
              if frame.type == 'error' then
                return 'error:' .. tostring(frame.code or '') .. (frame.unconfirmed == true and ':u1' or ':u0')
              end
              return ''
            end
            local headBefore = headSeq()
            local ackKey = KEYS[3]
            local prev = redis.call('HGET', ackKey, token)
            if prev then
              local prevSeq = tonumber(prev)
              if prevSeq then
                local body = head .. prev .. tail
                local okEntry, entry = pcall(redis.call, 'XRANGE', KEYS[2], prev .. '-0', prev .. '-0', 'COUNT', 1)
                if okEntry and type(entry) == 'table' and entry[1] then
                  local fields = entry[1][2]
                  local same = false
                  if type(fields) == 'table' then
                    for j = 1, #fields, 2 do
                      if fields[j] == 'frame' then
                        same = (fields[j + 1] == body)
                      end
                    end
                  end
                  if same then
                    local accepted = 0
                    local winnerVer = 0
                    if snapJson ~= '' then
                      local knownVer = tonumber(redis.call('GET', KEYS[9]) or '0') or 0
                      local exists = redis.call('EXISTS', KEYS[8]) == 1
                      if exists and knownVer >= candVer then
                        winnerVer = knownVer
                      else
                        local snapResult = writeSnapshot(prevSeq)
                        if snapResult == 0 then
                          accepted = 1
                          winnerVer = candVer
                        elseif snapResult == 2 then
                          return {0, 1, 0, 'SNAPSHOT_ROLLBACK_FAILED', '', 0, 0}
                        else
                          return {0, 1, 0, 'SNAPSHOT_WRITE_FAILED', '', 0, 0}
                        end
                      end
                    end
                    redis.call('EXPIRE', ackKey, ackTtl)
                    redis.call('EXPIRE', KEYS[1], ttl)
                    redis.call('EXPIRE', KEYS[2], ttl)
                    redis.call('EXPIRE', KEYS[4], ttl)
                    return {prevSeq, 0, 1, 'IDEMPOTENT', body, accepted, winnerVer}
                  end
                end
              end
            end
            local tailMs = 0
            local tailTerminal = ''
            local tailBody = ''
            local okTail, lastEntries = pcall(redis.call, 'XREVRANGE', KEYS[2], '+', '-', 'COUNT', 1)
            if not okTail or type(lastEntries) ~= 'table' then
              return {0, 1, 0, 'ARCHIVE_UNAVAILABLE', ''}
            end
            if lastEntries[1] then
              local idText = tostring(lastEntries[1][1])
              tailMs = tonumber(string.match(idText, '^(%d+)') or '0') or 0
              local fields = lastEntries[1][2]
              if type(fields) == 'table' then
                for j = 1, #fields, 2 do
                  if fields[j] == 'frame' then tailBody = fields[j + 1] end
                end
              end
              if tailMs <= 0 or tailBody == '' then
                return {0, 1, 0, 'ARCHIVE_CORRUPT', ''}
              end
              local okFrame, tailFrame = pcall(cjson.decode, tailBody)
              if not okFrame or type(tailFrame) ~= 'table' or type(tailFrame.type) ~= 'string' then
                return {0, 1, 0, 'ARCHIVE_CORRUPT', ''}
              end
              tailTerminal = terminalIdentity(tailFrame)
            end
            if exactSeq > 0 then
              local exactText = string.format('%.0f', exactSeq)
              local okExact, exactEntries = pcall(redis.call, 'XRANGE', KEYS[2], exactText .. '-0', exactText .. '-0', 'COUNT', 1)
              if not okExact or type(exactEntries) ~= 'table' then
                return {0, 1, 0, 'ARCHIVE_UNAVAILABLE', ''}
              end
              if exactEntries[1] then
                local exactBody = ''
                local fields = exactEntries[1][2]
                if type(fields) == 'table' then
                  for j = 1, #fields, 2 do
                    if fields[j] == 'frame' then exactBody = fields[j + 1] end
                  end
                end
                local candidate = head .. exactText .. tail
                if exactBody == candidate then
                  redis.call('HSET', ackKey, token, exactText)
                  redis.call('EXPIRE', ackKey, ackTtl)
                  redis.call('EXPIRE', KEYS[1], ttl)
                  redis.call('EXPIRE', KEYS[2], ttl)
                  redis.call('EXPIRE', KEYS[4], ttl)
                  return {exactSeq, 0, 1, 'IDEMPOTENT', candidate}
                end
                return {0, 0, 0, 'EXPLICIT_SEQ_TAKEN', ''}
              end
              if exactSeq <= tailMs then
                return {0, 0, 0, 'EXPLICIT_SEQ_BEHIND', ''}
              end
            end
            if tailTerminal ~= '' then
              if incomingTerminal == tailTerminal then
                local accepted = 0
                local winnerVer = 0
                if snapJson ~= '' then
                  local knownVer = tonumber(redis.call('GET', KEYS[9]) or '0') or 0
                  local exists = redis.call('EXISTS', KEYS[8]) == 1
                  if exists and knownVer >= candVer then
                    winnerVer = knownVer
                  else
                    local snapResult = writeSnapshot(tailMs)
                    if snapResult == 0 then
                      accepted = 1
                      winnerVer = candVer
                    elseif snapResult == 2 then
                      return {0, 1, 0, 'SNAPSHOT_ROLLBACK_FAILED', '', 0, 0}
                    else
                      return {0, 1, 0, 'SNAPSHOT_WRITE_FAILED', '', 0, 0}
                    end
                  end
                end
                redis.call('HSET', ackKey, token, string.format('%.0f', tailMs))
                redis.call('EXPIRE', ackKey, ackTtl)
                redis.call('EXPIRE', KEYS[1], ttl)
                redis.call('EXPIRE', KEYS[2], ttl)
                redis.call('EXPIRE', KEYS[4], ttl)
                return {tailMs, 0, 1, 'TERMINAL_IDEMPOTENT', tailBody, accepted, winnerVer}
              end
              if incomingTerminal ~= '' then
                return {tailMs, 0, 0, 'TERMINAL_CONFLICT', tailBody}
              end
              return {tailMs, 0, 0, 'TERMINAL_AFTER', tailBody}
            end
            if snapJson ~= '' then
              local knownVer = tonumber(redis.call('GET', KEYS[9]) or '0') or 0
              if knownVer > 0 and knownVer >= candVer then
                return {0, 0, 0, 'SNAPSHOT_STALE', '', 0, knownVer}
              end
            end
            local cur = exactSeq
            local degraded = 0
            if exactSeq == 0 then
              cur = redis.call('INCR', KEYS[1])
              if cur == 1 or forceRepair == 1 then
                local anchor = math.max(fallbackLast, tailMs)
                local okProbe, entries = pcall(redis.call, 'XREVRANGE', KEYS[2], '+', '-', 'COUNT', probe)
                if okProbe and type(entries) == 'table' then
                  for i = 1, #entries do
                    local fields = entries[i][2]
                    if type(fields) == 'table' then
                      for j = 1, #fields, 2 do
                        if fields[j] == 'seq' then
                          local v = tonumber(fields[j + 1])
                          if v and v > anchor then anchor = v end
                        end
                      end
                    end
                  end
                else
                  degraded = 1
                end
                if anchor >= cur then
                  cur = redis.call('INCRBY', KEYS[1], string.format('%.0f', anchor + 1 - cur))
                end
              elseif tailMs >= cur then
                cur = redis.call('INCRBY', KEYS[1], string.format('%.0f', tailMs + 1 - cur))
              end
              if degraded == 1 and cur == 1 then
                redis.call('EXPIRE', KEYS[1], ttl)
                return {0, 1, 0, 'SEQUENCE_UNCONFIRMED', ''}
              end
            end
            local seqText = string.format('%.0f', cur)
            local body = head .. seqText .. tail
            local hasSnapshot = redis.call('EXISTS', KEYS[8]) == 1
            if hasSnapshot then
              -- 已有权威快照：delta 不物化也不裁剪，未覆盖尾部必须保留。
              redis.call('XADD', KEYS[2], seqText .. '-0', 'seq', seqText, 'frame', body)
            elseif redis.call('XLEN', KEYS[2]) > 0 then
              -- 快照缺失但已有历史：禁止近似裁剪（那是唯一可恢复的尾部）。
              redis.call('XADD', KEYS[2], seqText .. '-0', 'seq', seqText, 'frame', body)
            else
              -- 真正空流（新轮首帧前）：窗口上限无害。
              redis.call('XADD', KEYS[2], 'MAXLEN', '~', window, seqText .. '-0', 'seq', seqText, 'frame', body)
            end
            redis.call('HSET', ackKey, token, seqText)
            redis.call('EXPIRE', ackKey, ackTtl)
            redis.call('EXPIRE', KEYS[1], ttl)
            redis.call('EXPIRE', KEYS[2], ttl)
            redis.call('EXPIRE', KEYS[4], ttl)
            if redis.call('EXISTS', KEYS[8]) == 1 then
              redis.call('EXPIRE', KEYS[8], ttl)
              redis.call('EXPIRE', KEYS[9], ttl)
            end
            local acceptedVer = 0
            local lenBeforeTrim = 0
            if snapJson ~= '' then
              local knownVer = tonumber(redis.call('GET', KEYS[9]) or '0') or 0
              if candVer > knownVer then
                local snapResult = writeSnapshot(cur)
                if snapResult ~= 0 then
                  local okDel, deleted = pcall(redis.call, 'XDEL', KEYS[2], seqText .. '-0')
                  redis.call('HDEL', ackKey, token)
                  if snapResult == 2 or not okDel or (tonumber(deleted) or 0) < 1 then
                    return {0, 1, 0, 'SNAPSHOT_ROLLBACK_FAILED', '', 0, 0}
                  end
                  return {0, 1, 0, 'SNAPSHOT_WRITE_FAILED', '', 0, 0}
                end
                acceptedVer = candVer
                local len = redis.call('XLEN', KEYS[2])
                lenBeforeTrim = len
                if window > 0 and len > window then
                  redis.call('XTRIM', KEYS[2], 'MAXLEN', '=', window)
                end
              elseif hasSnapshot then
                redis.call('EXPIRE', KEYS[8], ttl)
                redis.call('EXPIRE', KEYS[9], ttl)
              end
            end
            local headAfter = headSeq()
            -- 真实裁剪的唯一判据：本次落档让幸存首条前移（XTRIM 真的丢了条目）。
            -- 低水位与 c1.streamTrimmed 都只认它；未裁剪的落档一律 trimmed=0。
            local trimmed = (headBefore and headAfter and headAfter > headBefore) and 1 or 0
            if trimmed == 1 then
              local known = tonumber(redis.call('GET', KEYS[4]) or '0') or 0
              if headAfter > known then
                redis.call('SET', KEYS[4], string.format('%.0f', headAfter), 'EX', ttl)
              else
                redis.call('EXPIRE', KEYS[4], ttl)
              end
            end
            return {cur, degraded, 0, 'APPENDED', body, acceptedVer > 0 and 1 or 0, acceptedVer,
              trimmed, lenBeforeTrim, headAfter or 0}
            """;

    /**
     * 裁剪低水位标记脚本的标记（替身按它分派）。
     */
    static final String XTRIM_MARK = "AI_XTRIM_MARK";

    /**
     * <b>只升不降</b>地记录裁剪低水位（{@code GET → SET max → EXPIRE}），一次脚本一次往返。
     *
     * <p>为什么必须原子：并行的多个写口（原子落档 / 精确号落档）都会各自观察
     * "自己那次 XADD 之后的幸存首条"；用 {@code GET}+{@code SET} 两步会互相覆盖，低水位可能被
     * <b>压回</b>更小的号 —— 于是"确实被裁过"的读者反而读不到截断。
     */
    private static final String XTRIM_BODY = """
            -- AI_XTRIM_MARK v1: 裁剪低水位只升不降（KEYS[1] = ai:xtrim，ARGV = [新低水位, ttl 秒]）
            local next = tonumber(ARGV[1]) or 0
            local ttl = tonumber(ARGV[2]) or 1
            local known = tonumber(redis.call('GET', KEYS[1]) or '0') or 0
            if next > known then
              redis.call('SET', KEYS[1], string.format('%.0f', next), 'EX', ttl)
              return {next}
            end
            redis.call('EXPIRE', KEYS[1], ttl)
            return {known}
            """;

    private static final RedisScript<List> XTRIM_SCRIPT = xtrimScript();

    private static RedisScript<List> xtrimScript() {
        org.springframework.data.redis.core.script.DefaultRedisScript<List> script =
                new org.springframework.data.redis.core.script.DefaultRedisScript<>();
        script.setScriptText(XTRIM_BODY);
        script.setResultType(List.class);
        return script;
    }

    /**
     * 原子落档脚本（结果 = 序号、降级位、幂等位、结局、已归档原文）。
     */
    private static final RedisScript<List> APPEND_SCRIPT = appendScript();

    private static RedisScript<List> appendScript() {
        org.springframework.data.redis.core.script.DefaultRedisScript<List> script =
                new org.springframework.data.redis.core.script.DefaultRedisScript<>();
        script.setScriptText(APPEND_BODY);
        script.setResultType(List.class);
        return script;
    }

    private static RedisScript<List> seqNextScript() {
        org.springframework.data.redis.core.script.DefaultRedisScript<List> script =
                new org.springframework.data.redis.core.script.DefaultRedisScript<>();
        script.setScriptText(SEQ_NEXT_BODY);
        script.setResultType(List.class);
        return script;
    }

    private final StringRedisTemplate redis;


    private final AiProperties properties;

    /**
     * 窗口（生产 = {@link #STREAM_WINDOW}；包内构造器给单测一个小窗口，避免 6000 帧语料）。
     */
    private final int streamWindow;

    /**
     * 进程内每轮簿记的<b>硬上限</b>（帧序号/资源修复批）。
     *
     * <p>取值依据：单实例同时"活着"的 run 数由挂起/并发连接数决定，正常远小于本值
     * （会话门 + 连接数上界）；本值只是<b>兜底界</b> —— 让"终态回收漏了一轮"不会变成无界增长。
     */
    static final int MAX_TRACKED_RUNS = 4096;

    /**
     * 空闲簿记的清理检查间隔（毫秒）：每帧都做一次 CAS 太贵，一拍一次足够。
     */
    static final long SWEEP_INTERVAL_MS = 60_000L;

    /**
     * 取号脚本的<b>最多尝试次数</b>：只在"刚重建的计数器 + 归档末号读不出"（脚本拒绝交出
     * 低号，返回 0）时重试 —— 瞬时抖动第二拍通常就恢复，因此界取 2；不收敛就交给进程内降级计数
     * （WARN，跨实例不重号承诺暂停），绝不把"可能是重复"的低号发出去。
     */
    static final int SEQ_ALLOCATE_ATTEMPTS = 2;

    /**
     * 原子落档的<b>最多尝试次数</b>（Task 2）：一次"原样 + 回包未知/号不可证时的重试"。
     *
     * <p>重试的两种触发都<b>不会</b>产生第二条记录：① 回包未知（{@code XADD} 可能已成功）——
     * 下一拍用<b>同一个 token</b>，脚本按精确 ID + 本次帧体判幂等；② 脚本拒绝交出"刚重建且末号
     * 读不出"的低号（返回 0）—— 下一拍带 {@code forceRepair} 重锚。取 3 见既有经验：并发竞争下
     * 第二拍通常就落定。不收敛就<b>不交付</b>该帧（WARN），绝不退回"先发出去再说"。
     */
    static final int APPEND_ATTEMPTS = 3;

    /**
     * 快照默认字节上限（与 {@code app.ai.stream.byte-budget} 默认值同级的安全兜底）。
     *
     * <p>{@code stream.byte-budget} 是 Stream 字节治理开关：{@code 0} 只表示关闭 Stream 治理，
     * <b>不</b>解除快照上限；快照始终受本兜底约束，避免无界字符串。
     */
    static final long DEFAULT_SNAPSHOT_BYTE_LIMIT = 64L * 1024 * 1024;

    /**
     * 本实例的快照字节上限（生产恒为 {@link #DEFAULT_SNAPSHOT_BYTE_LIMIT}；单测经包级构造注入小值）。
     */
    private final long snapshotByteLimit;

    /**
     * 进程内时钟（单测可注入，让"归档到期"可确定性地推进）。
     */
    private final LongSupplier clock;

    /**
     * 每轮的<b>进程内簿记</b>（帧序号/资源修复批：合并成一条，生命周期只有一处）。
     *
     * <p>此前是四张按 runId 无界的 Map/Set（降级号、观察到的最大载荷、三类告警位）：
     * 每轮各一条，只有进程重启才释放。现在一条 {@link RunState} 承载全部，
     * 生命周期由两条口径兜住：终态 {@link #forget(String)}（谁结束谁释放）+ 到期/超上限清理
     * （{@link #sweepIdle(long)}：归档 TTL 之后这些簿记已无意义，且总量恒 ≤ {@link #MAX_TRACKED_RUNS}）。
     *
     * <p>清掉簿记不会影响正确性：取号锚点与末号都在 Redis（归档 + {@code ai:seq}），
     * 进程内簿记只是降级兜底与"每轮一次"的日志节流；重建时按归档末号重锚（见 {@link #nextFallbackSeq}）。
     */
    private final Map<String, RunState> runStates = new ConcurrentHashMap<>();

    /**
     * 最近一次到期清理的时刻（毫秒），只让一拍真正做清理。
     */
    private final AtomicLong lastSweepMs = new AtomicLong();

    /**
     * 每轮簿记：降级号 + 观察到的最大载荷 + 三个"每轮一次"告警位 + 最后触达时刻。
     */
    static final class RunState {

        /**
         * 降级号的"尚未初始化"哨兵（首次降级时按归档末号锚定）。
         */
        static final long UNINITIALIZED = -1L;

        /**
         * 降级号（Redis 取号失败期间的进程内单调兜底；{@link #UNINITIALIZED} = 未初始化）。
         */
        final AtomicLong fallbackSeq = new AtomicLong(UNINITIALIZED);

        /**
         * 本轮<b>观察到的最大帧载荷字节数</b>（Redis 容量专项 A 的"每条上界"输入）。
         *
         * <p>为什么是"观察到的"而不是配置的 64KB 上界：静态按 64KB 折算会把所有轮次的窗口从 6000
         * 压到 ~1000（正常小帧轮次的白白损失）；按实际见过的最大帧折算，小帧轮次保持既有回放深度，
         * 只有真出现大帧的轮次才收窄。上界仍是<b>可证</b>的：此后每条记录都 ≤ 本值 + 固定开销。
         *
         * <p>进程内口径（不跨实例共享）。界因此是<b>单实例可证</b>的：同一实例的后续落档都按它收窄；
         * <b>多实例</b>交叉写大帧时，另一个实例（没观察过那个大帧）仍按自己的窗口写，
         * 全局字节上界退化为"各实例各自观察之和"。
         */
        final AtomicLong observedPayloadBytes = new AtomicLong();

        /**
         * 已就"原子落档降级（归档末号读不出）"告警过（同一轮只吼一次，避免并发竞争期刷日志）。
         *
         * <p>它记录的是<b>号源降级</b>这件事：末号读不出时无法证明"本号未被用过"，
         * 因此这一拍不宣称多实例顺序成立（帧仍会归档，但可观测面必须留痕）。
         */
        final AtomicBoolean repairDegradedWarned = new AtomicBoolean();

        /**
         * 已就"字节预算成为约束"告警过。
         */
        final AtomicBoolean byteCapWarned = new AtomicBoolean();

        /**
         * 已就"真实裁剪"告警过（每轮一次；后续裁剪只计 DEBUG）。
         */
        final AtomicBoolean realTrimWarned = new AtomicBoolean();

        /**
         * 已就"预算不足以下限窗口"告警过。
         */
        final AtomicBoolean byteFloorWarned = new AtomicBoolean();

        /**
         * 已就"原子落档失败（该帧未进事件日志）"告警过（每轮一次）。
         *
         * <p>为什么按轮节流：Redis 抖动期可能连续丢很多帧，逐帧 WARN 会把日志刷满；量级由
         * {@link RedisDegradation#A7_FRAME_APPEND} 的计数负责（事件粒度 = 帧），日志只负责"有这回事"。
         */
        final AtomicBoolean appendFailureWarned = new AtomicBoolean();

        /**
         * <b>上一次取号是降级结果</b>：脚本回包带 {@code degraded=1} 时置位，
         * 下一次取号据此带 {@code forceRepair} 重读归档末号并原子抬号（成功即清位）。
         *
         * <p>为什么必须有这个位：判据 {@code cur == 1 || cur <= 降级号} 只覆盖"计数器刚重建/还没追上"，
         * 一旦计数器越过 1 就<b>永不重试</b> —— 旧文案承诺的"下一次取号会再试"是空头支票，
         * 归档恢复可读后号仍停在重建后的低位、持续与归档重叠。
         */
        final AtomicBoolean repairDegraded = new AtomicBoolean();

        /**
         * 最后触达时刻（毫秒）：到期清理与超上限淘汰都按它排序。
         */
        volatile long lastTouchMs;

        RunState(long nowMs) {
            this.lastTouchMs = nowMs;
        }

    }

    @Autowired
    public RedisFrameStore(StringRedisTemplate redis, AiProperties properties) {
        this(redis, properties, STREAM_WINDOW, System::currentTimeMillis);
    }

    RedisFrameStore(StringRedisTemplate redis, AiProperties properties, int streamWindow) {
        this(redis, properties, streamWindow, System::currentTimeMillis);
    }

    /**
     * 包内构造器（单测）：额外注入时钟，让"归档到期"可确定性推进。
     */
    RedisFrameStore(StringRedisTemplate redis, AiProperties properties, int streamWindow,
                    LongSupplier clock) {
        this(redis, properties, streamWindow, clock, DEFAULT_SNAPSHOT_BYTE_LIMIT);
    }

    /**
     * 包内构造器（单测）：额外注入快照字节上限（避免为测试分配 64MiB，也不提供可变生产静态）。
     */
    RedisFrameStore(StringRedisTemplate redis, AiProperties properties, int streamWindow, long snapshotByteLimit) {
        this(redis, properties, streamWindow, System::currentTimeMillis, snapshotByteLimit);
    }

    /**
     * 全参包内构造器：时钟与快照上限只在测试装配注入。
     */
    RedisFrameStore(StringRedisTemplate redis, AiProperties properties, int streamWindow,
                    LongSupplier clock, long snapshotByteLimit) {
        this.redis = redis;
        this.properties = properties;
        this.streamWindow = streamWindow > 0 ? streamWindow : STREAM_WINDOW;
        this.clock = ObjectUtils.getIfNull(clock, (LongSupplier) System::currentTimeMillis);
        this.snapshotByteLimit = snapshotByteLimit;
        this.lastSweepMs.set(this.clock.getAsLong());
    }

    // ── 键名 ────────────────────────────────────────────────────────────────
    // B23L1 批①（收口版）：两族键名一律走 {@link RunStore#runScopedKey}
    // （{@code <prefix>{c:<escaped-cid>}:<runId>}），与 RunStore 的续期/删除口**逐字同键**。
    // 这里加 tag 的目的不是本类需要同槽（本类的读都是单键命令），而是"一轮的全部键同槽"——
    // 写方与删方必须落在同一个键上，否则事件日志永不回收、也永不续期。

    public String streamKey(String runId) {
        return RunStore.runScopedKey(STREAM_PREFIX, runId);
    }

    public String seqKey(String runId) {
        return RunStore.runScopedKey(RunStore.SEQ_PREFIX, runId);
    }

    /**
     * 裁剪低水位键（{@code ai:xtrim:{c:<escaped-cid>}:<runId>}；不存在 = 从未裁剪过）。
     */
    public String trimKey(String runId) {
        return RunStore.runScopedKey(XTRIM_PREFIX, runId);
    }

    // ── FrameStore ──────────────────────────────────────────────────────────

    /**
     * 取号（<b>一次原子脚本</b>）：{@code INCR} → 必要时按归档末号抬号 → {@code EXPIRE}。
     *
     * <h2>为什么必须是脚本而不是"INCR + 修复"两条命令（资源/帧序号修复批）</h2>
     * {@code ai:seq} 键可能因 26h 无写而过期、被 {@code deleteRun} 删掉，或 Redis 抖动期改走了
     * 进程内降级号 —— 三种情形都会让 {@code INCR} 从 1 重来，于是新帧与历史帧同号：
     * {@code mergeBySeq} 同号合并丢一帧、前端 {@code lastSeq} 倒退（M-1）。
     *
     * <p>
     * 旧修复是"读归档末号 → {@code SET ai:seq = anchor} → {@code INCR}"：读与写<b>不是原子的</b>，
     * 而且 {@code SET} 是<b>无条件写</b> —— 并发下只有"拿到 1 号"的线程会去修复，
     * 同一瞬间拿到 2..N 的线程已经把 2..N 交给出帧方并返回：如果归档里正好有 2..N，
     * 那一轮就复用了已发（已落档）的号。本类把三件事收进<b>同一段脚本</b>：
     * Redis 串行执行脚本 ⇒ 后到者看到的必然是已抬高的计数器，
     * <b>任何并发（含跨实例）都不会复用已发号</b>。
     *
     * <p>
     * 脚本只在"键刚重建（{@code INCR} 返回 1）"、"号落后于本进程降级号"或"上一次取号是降级结果
     * （{@code forceRepair}）"时才读归档末号（{@code XREVRANGE} 取末尾 {@value #TAIL_PROBE} 条的最大
     * {@code seq}），常规路径就只是一次 {@code INCR} + {@code EXPIRE} ——
     * 比"INCR、EXPIRE 两次往返"还少一次。
     *
     * <h2>锚点读不出时的三条退让</h2>
     * <ol>
     * <li><b>刚重建 + 锚点读不出 ⇒ 不交出这个 1</b>：归档里可能已有 1..N，交出去等于复用已发号。
     * 脚本返回 {@code {0, degraded}}，本方法带 {@code forceRepair} <b>立刻重试</b>一次
     * （瞬时抖动通常第二拍即恢复 ⇒ 号直接跳到归档末号之后）。第二拍仍不可读时，发出的是
     * 计数器上的下一个号（{@code 2}、{@code 3}…）—— 它与归档**可能**重叠（末号不可读时没有可证明
     * 唯一的号），但<b>不会</b>再是发放口刚重建的那个低号；同时置降级位 + WARN 留痕，
     * 归档一旦恢复可读，下一次取号即跳到末号之后。</li>
     * <li><b>号落后于降级号 + 锚点读不出 ⇒ 至少跳到降级号 + 1</b>：抬号锚点以本进程降级号为底，
     * 因此绝不与"已经发出去的降级号"重叠。</li>
     * <li><b>降级结果要能自我修复</b>：回包带 {@code degraded} ⇒ 记 {@link RunState#repairDegraded}，
     * <b>下一次取号</b>带 {@code forceRepair} 重读末号并原子抬号，成功即清位 ——
     * 而不是只在文案里承诺"下次再试"。</li>
     * </ol>
     *
     * <p>
     * <b>可观测</b>：降级/拒绝都计入 {@code /api/ai/health} 的降级面（WARN 每轮一次 + 取号回退到
     * 进程内计数时另有一条 WARN）；脚本回包的编解码兼容 {@code Number}/{@code String}/{@code byte[]}
     * （不同客户端与序列化器的整数回复类型不同，只认 {@code Number} 会把正常取号误判成失败）。
     */
    @Override
    public long nextSeq(String runId) {
        RunState state = state(runId);
        try {
            for (int attempt = 0; attempt < SEQ_ALLOCATE_ATTEMPTS; attempt++) {
                SeqAllocation allocation = allocate(runId, state);
                if (allocation.degraded()) {
                    // 记下降级位：下一次取号据此强制重读末号（自我修复），而不是"只承诺不重试"。
                    state.repairDegraded.set(true);
                    if (state.repairDegradedWarned.compareAndSet(false, true)) {
                        log.warn("seq fallback repair degraded runId={} (archive tail unreadable; "
                                        + "returning auto-increment seq; later allocations keep retrying)",
                                runId);
                    }
                } else {
                    state.repairDegraded.set(false);
                }
                if (allocation.seq() > 0L) {
                    return allocation.seq();
                }
                // seq == 0 = 脚本拒绝交出"刚重建且无法证明未被用过"的低号 ⇒ 带 forceRepair 再试一次。
            }
            throw new IllegalStateException("Sequence script could not confirm uniqueness (failed to read consecutive archive tail sequences)");
        } catch (Exception ex) {
            long fallback = nextFallbackSeq(runId);
            log.warn("seq allocation degraded to in-process counter runId={} seq={} "
                            + "(Redis unavailable; cross-instance ordering not guaranteed)",
                    runId, fallback, ex);
            return fallback;
        }
    }

    /**
     * 执行一次取号脚本（{@code forceRepair} 由上一条结论决定），并把回包解码成
     * {@code {seq, degraded}}（{@code seq == 0} = 脚本拒绝交出低号）。
     */
    private SeqAllocation allocate(String runId, RunState state) {
        long fallbackLast = Math.max(0L, state.fallbackSeq.get());
        long ttlSeconds = Math.max(1L, ttl().toSeconds());
        List<?> result = this.redis.execute(SEQ_NEXT_SCRIPT,
                List.of(seqKey(runId), streamKey(runId)),
                String.valueOf(ttlSeconds), String.valueOf(fallbackLast), String.valueOf(TAIL_PROBE),
                state.repairDegraded.get() ? "1" : "0");
        if (CollectionUtils.isEmpty(result)) {
            throw new IllegalStateException("Sequence script returned null");
        }
        long seq = scriptSeq(result.getFirst());
        boolean degraded = CollectionUtils.size(result) > 1 && scriptSeq(result.get(1)) != 0L;
        return new SeqAllocation(seq, degraded);
    }

    /**
     * 脚本回包元素的解码：兼容 {@code Number} / {@code String} / {@code byte[]}。
     *
     * <p>同一段脚本在不同客户端/序列化器下回来的是不同类型（Lettuce 整数回复 / 字符串编解码 /
     * 原始字节编解码）。只认 {@code Number} 会把后两种误判成"取号失败"⇒ 静默掉进进程内降级号
     * （跨实例不重号承诺失效）。解不出来的值一律按 0 处理（调用方会走"拒绝/重试/降级"的既定路径）。
     */
    private static long scriptSeq(Object value) {
        if (value == null) {
            return 0L;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof byte[] bytes) {
            return parseSeq(org.apache.commons.codec.binary.StringUtils.newStringUtf8(bytes));
        }
        return parseSeq(String.valueOf(value));
    }

    private static long parseSeq(String text) {
        return NumberUtils.toLong(StringUtils.trimToEmpty(text), 0L);
    }

    /**
     * 一次脚本取号的结果：{@code seq <= 0} = 脚本拒绝交出低号（需重试/降级）。
     */
    private record SeqAllocation(long seq, boolean degraded) {
    }

    private static final long UNSPECIFIED_EPOCH = -1L;

    @Override
    public void append(String runId, Map<String, Object> frame) {
        appendAndGetSeq(runId, frame, null, UNSPECIFIED_EPOCH);
    }

    /**
     * 按<b>帧体里的号</b>精确落档（显式 ID {@code <seq>-0}），带工厂时负载在落档前生成。
     *
     * <p>expectedEpoch 是调用方实际持有的写权限事实，直接进入 {@link #APPEND_BODY}；
     * 未显式给出时，仅允许既有 runEpoch=0 且 fence=0 的 lease-less 快照，绝不从快照借取新 epoch。
     */
    AppendResult appendAndGetSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
                                 long expectedEpoch) {
        String type = String.valueOf(frame.get("type"));
        if (Objects.equals(RunStore.HEARTBEAT_TYPE, type)) {
            return AppendResult.skipped();
        }
        long seq = seqOf(frame);
        if (seq <= 0L) {
            if (log.isDebugEnabled()) {
                log.debug("event log skipping frame without seq runId={} type={}", runId, type);
            }
            return AppendResult.skipped();
        }
        byte[] payload = producePayload(runId, type, frame, payloadFactory);
        if (payload == null) {
            return AppendResult.skipped();
        }
        RunState state = state(runId);
        int window = windowForPayload(
                state.observedPayloadBytes.accumulateAndGet(ArrayUtils.getLength(payload), Math::max));
        noteByteGovernance(runId, state, window);
        return appendExact(runId, frame, type, seq, payload, Math.max(1L, ttl().toSeconds()), window, expectedEpoch);
    }

    /**
     * <b>原子落档</b>：最终号分配与 Stream 归档在同一次 Redis 脚本里完成（见 {@link #APPEND_BODY}）。
     *
     * <p>口径（缺一条即错）：
     * <ol>
     * <li><b>一次脚本</b>：定号（{@code INCR} + 表尾单调保险 + 计数器重建重锚）与 {@code XADD} 同一拍，
     *     于是"分配序 == 归档序"，不再有"先取低号、被越过后改高号"的窗口；</li>
     * <li><b>负载与最终号同源</b>：先在<b>每次出帧唯一</b>的号占位（{@link #newSeqPlaceholder()}，
     *     18 位数字 = 恒定宽度，≥ 任何真实号）下调用工厂（截断/序列化因此是保守的），
     *     再切出占位前后两段交给脚本，脚本把真号拼回去归档 —— 回传的 {@code payload} 是
     *     <b>拼好的归档字节</b>，实时投递原样使用。<b>占位不唯一时明确失败</b>（该帧不落档），
     *     绝不退化到"先取号再落档"的两步式（那会重新打开低号被越过的窗口）；</li>
     * <li><b>未知回包按精确 ID + 本次帧体判幂等</b>：每次调用生成一个 token，脚本在归档时把它记成
     *     {@code token → seq}（短 TTL 同槽键）。重试命中 token ⇒ 读 {@code <seq>-0} 那一条并逐字节比对
     *     本次帧体，一致才算"已归档"。<b>不看表尾</b>（表尾那时可能已是别人的帧）；</li>
     * <li><b>失败即不交付</b>：{@code seq <= 0} ⇒ 出帧方不扇出、不推进游标、不发唤醒；
     *     降级（末号读不出）继续 WARN + 计数，但<b>不</b>宣称多实例顺序成立。</li>
     * </ol>
     *
     * @return 归档号 + 归档字节；{@link AppendResult#skipped()} = 本次没有归档（不得交付）
     */
    @Override
    public boolean supportsUiSnapshotMaterialization() {
        return true;
    }

    /**
     * 本轮的有效回放窗口（条）：与本轮落档用的 {@code window} 同一个值（字节预算收窄后）。
     * 调用方（emitter）用它约束"边界之间累积的 delta 条目"，不另造阈值配置。
     */
    @Override
    public int effectiveReplayWindow(String runId) {
        return effectiveWindow(runId);
    }

    @Override
    public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
                                             long expectedEpoch) {
        return appendAndAllocateSeq(runId, frame, payloadFactory, null, expectedEpoch);
    }

    @Override
    public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
                                             SnapshotCandidate snapshot, long expectedEpoch) {
        String type = String.valueOf(frame.get("type"));
        if (Objects.equals(RunStore.HEARTBEAT_TYPE, type)) {
            return AppendResult.skipped();
        }
        long placeholder = snapshot == null ? newSeqPlaceholder() : snapshot.placeholderSeq();
        String snapshotJson = snapshot == null ? "" : snapshot.json();
        int snapshotPlaceholders = verifySnapshotCandidate(runId, type, snapshot, snapshotJson, placeholder);
        if (snapshotPlaceholders < 0) {
            return AppendResult.skipped();
        }
        PayloadSplit prepared = buildPlaceholderPayload(runId, type, frame, payloadFactory, placeholder);
        if (prepared == null) {
            return AppendResult.skipped();
        }
        RunState state = state(runId);
        int window = windowForPayload(
                state.observedPayloadBytes.accumulateAndGet(prepared.payloadLength(), Math::max));
        noteByteGovernance(runId, state, window);
        long ttlSeconds = Math.max(1L, ttl().toSeconds());
        String token = UUID.randomUUID().toString();
        boolean forceRepair = state.repairDegraded.get();
        // 回包未知的重试<b>最多一次</b>：每次重试都是持出帧锁跑一遍脚本
        // （INCR + XADD），回包持续丢失时多试只会把锁占住更久；而同 token 的幂等判定是确定性的
        // —— 第二次认不出，第三次也不会认出。
        return appendWithRetries(runId, frame, type, prepared.split(), state, token, ttlSeconds, window,
                forceRepair, expectedEpoch, 0L, snapshotPlaceholders, snapshotJson,
                Long.toString(placeholder), snapshot == null ? 0L : snapshot.version());
    }

    /**
     * 校验快照候选并在失败时记错误日志：无候选返回 {@code 0}；候选无法唯一物化、超出流字节预算
     * 或占位出现次数不符时返回 {@code -1}（调用方不落档）。
     */
    private int verifySnapshotCandidate(String runId, String type, SnapshotCandidate snapshot,
                                        String snapshotJson, long placeholder) {
        if (snapshot == null) {
            return 0;
        }
        if (StringUtils.isEmpty(snapshotJson)
                || !Strings.CS.contains(snapshotJson, Long.toString(placeholder))) {
            log.error("ui snapshot candidate cannot be materialized uniquely runId={} type={} (frame not archived)",
                    runId, type);
            return -1;
        }
        long configuredBudget = this.properties.getStream().getByteBudget();
        long snapshotByteBudget = configuredBudget > 0 ? configuredBudget : snapshotByteLimit;
        if (ArrayUtils.getLength(snapshotJson.getBytes(StandardCharsets.UTF_8)) > snapshotByteBudget) {
            log.error("ui snapshot exceeds stream byte budget runId={} type={} bytes={} budget={} "
                            + "(frame not archived; no truncation)", runId, type,
                    ArrayUtils.getLength(snapshotJson.getBytes(StandardCharsets.UTF_8)), snapshotByteBudget);
            return -1;
        }
        int snapshotPlaceholders = snapshotPlaceholderCount(snapshotJson, Long.toString(placeholder));
        if (snapshotPlaceholders <= 0) {
            log.error("ui snapshot candidate carries the seq placeholder outside coveredSeq/snapshotVersion/"
                            + "parts[].seq runId={} type={} (frame not archived; business payload must not carry it)",
                    runId, type);
            return -1;
        }
        return snapshotPlaceholders;
    }

    /**
     * 在"每次出帧唯一"的号占位下产负载：占位是 18 位数字，恒 ≥ 任何真实号 ⇒
     * 这里的截断判定对任何最终号都成立（最终号只会更窄）。
     *
     * <p>占位在负载里定位不到/不唯一（随机 18 位数字，正常不可能命中）时**明确失败**，
     * 绝不退化成"先取号、再按精确号落档"的两步式 —— 那条路会重新打开"取到低号却被表尾越过"
     * 的窗口，正是要消灭的形态。
     */
    private PayloadSplit buildPlaceholderPayload(String runId, String type, Map<String, Object> frame,
                                                 PayloadFactory payloadFactory, long placeholder) {
        frame.put(FIELD_SEQ, placeholder);
        byte[] placeholderPayload = producePayload(runId, type, frame, payloadFactory);
        if (placeholderPayload == null) {
            frame.remove(FIELD_SEQ);
            return null;
        }
        SeqSplit split = SeqSplit.of(placeholderPayload, placeholder);
        if (split == null) {
            frame.remove(FIELD_SEQ);
            log.error("event log cannot locate seq placeholder uniquely runId={} type={} (frame not archived; never degrade)",
                    runId, type);
            return null;
        }
        return new PayloadSplit(split, ArrayUtils.getLength(placeholderPayload));
    }

    private record PayloadSplit(SeqSplit split, int payloadLength) {
    }

    /**
     * 快照候选里占位号的应有出现次数：顶层 {@code coveredSeq}（必须为占位）、确实为占位的
     * {@code snapshotVersion}、以及每个 {@code parts[].seq}。
     *
     * <p>正文/参数/preflight 等业务字段夹带同值数字会与占位一起被脚本替换，等于静默改写业务文本，
     * 因此出现次数与应有数不一致即返回 {@code -1}，由调用方在 XADD 前失败关闭。
     */
    private static int snapshotPlaceholderCount(String json, String placeholder) {
        JsonNode root;
        try {
            root = AiJsonUtils.OBJECT_MAPPER.readTree(json);
        } catch (JsonProcessingException ex) {
            if (LogSampling.canAcquire("snapshot-placeholder-count-failed")) {
                log.warn("snapshot placeholder count read failed placeholder={} jsonChars={} (treated as mismatch)",
                        placeholder, StringUtils.length(json), ex);
            }
            return -1;
        }
        if (root == null || !root.isObject() || ObjectUtils.notEqual(placeholder, nodeText(root.get("coveredSeq")))) {
            return -1;
        }
        int expected = 1;
        if (Objects.equals(placeholder, nodeText(root.get("snapshotVersion")))) {
            expected++;
        }
        JsonNode parts = root.get("parts");
        if (parts != null && parts.isArray()) {
            for (JsonNode part : parts) {
                if (Objects.equals(placeholder, nodeText(part.get("seq")))) {
                    expected++;
                }
            }
        }
        return countOccurrences(json, placeholder) == expected ? expected : -1;
    }

    private static String nodeText(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int from = Strings.CS.indexOf(text, token);
        while (from >= 0) {
            count++;
            from = Strings.CS.indexOf(text, token, from + StringUtils.length(token));
        }
        return count;
    }

    private static String terminalIdentity(Map<String, Object> frame) {
        String type = String.valueOf(frame.get("type"));
        if (Objects.equals("done", type)) {
            return Objects.equals(Boolean.TRUE, frame.get("cancelled")) ? "done:1" : "done:0";
        }
        if (Objects.equals("error", type)) {
            Object code = frame.get("code");
            return "error:" + (code == null ? "" : String.valueOf(code))
                    + (Objects.equals(Boolean.TRUE, frame.get("unconfirmed")) ? ":u1" : ":u0");
        }
        return "";
    }

    /**
     * 执行一次原子落档脚本，并解码序号、降级位、结局与已归档原文。
     */
    private AppendAllocation allocateAndAppend(String runId, RunState state, String token, SeqSplit split,
                                               long ttlSeconds, int window, boolean forceRepair, long expectedEpoch, String terminalIdentity, long exactSeq,
                                               int snapshotPlaceholders, String snapshotJson, String snapshotPlaceholder,
                                               long snapshotVersion) {
        List<?> result = this.redis.execute(APPEND_SCRIPT,
                List.of(seqKey(runId), streamKey(runId), ackKey(runId), trimKey(runId),
                        RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, runId),
                        RunStore.runScopedKey(RunStore.RUN_STATE_PREFIX, runId),
                        RunStore.runScopedKey(RunStore.RUN_PREFIX, runId),
                        RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, runId),
                        RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, runId)),
                String.valueOf(ttlSeconds), String.valueOf(Math.max(0L, state.fallbackSeq.get())),
                String.valueOf(TAIL_PROBE), String.valueOf(window), forceRepair ? "1" : "0",
                String.valueOf(ACK_TTL_SECONDS), token, split.headText(), split.tailText(),
                String.valueOf(expectedEpoch), terminalIdentity, String.valueOf(exactSeq),
                snapshotJson, snapshotPlaceholder, String.valueOf(snapshotVersion),
                String.valueOf(snapshotPlaceholders));
        if (CollectionUtils.isEmpty(result)) {
            throw new IllegalStateException("Atomic archive script returned null");
        }
        AppendAllocation allocation = decodeAppendResult(result);
        if (allocation.degraded()) {
            state.repairDegraded.set(true);
            RedisDegradation.record(RedisDegradation.A4_FRAME_TAIL_READ);
            if (state.repairDegradedWarned.compareAndSet(false, true)) {
                log.warn("archive degraded runId={} (tail/probe unreadable or corrupt; append degraded or refused; next append re-anchors)", runId);
            }
        } else if (allocation.seq() > 0L) {
            state.repairDegraded.set(false);
        }
        return allocation;
    }

    /**
     * 解码脚本回包：序号、降级位、结局、快照错误/采纳结果与裁剪信息。
     */
    private static AppendAllocation decodeAppendResult(List<?> result) {
        long seq = scriptSeq(result.getFirst());
        boolean degraded = scriptSeq(result.get(1)) != 0L;
        boolean idempotent = CollectionUtils.size(result) > 2 && scriptSeq(result.get(2)) != 0L;
        String replyOutcome = CollectionUtils.size(result) > 3 ? scriptText(result.get(3)) : "";
        String snapshotError = snapshotErrorOf(replyOutcome);
        FrameStore.AppendOutcome outcome = snapshotError != null ? FrameStore.AppendOutcome.SKIPPED
                : appendOutcomeOf(replyOutcome, idempotent);
        byte[] archivedPayload = CollectionUtils.size(result) > 4 ? scriptPayload(result.get(4)) : null;
        boolean snapshotAccepted = CollectionUtils.size(result) > 5 && scriptSeq(result.get(5)) != 0L;
        long acceptedSnapshotVersion = CollectionUtils.size(result) > 6 ? scriptSeq(result.get(6)) : 0L;
        // 真实裁剪 = 脚本确认"本次落档让幸存首条前移"（XTRIM 真的丢了条目）；未裁剪一律 false。
        boolean trimmed = CollectionUtils.size(result) > 7 && scriptSeq(result.get(7)) != 0L;
        long lenBeforeTrim = CollectionUtils.size(result) > 8 ? scriptSeq(result.get(8)) : 0L;
        long lowWater = CollectionUtils.size(result) > 9 ? scriptSeq(result.get(9)) : 0L;
        return new AppendAllocation(seq, degraded, outcome, archivedPayload, snapshotError, snapshotAccepted,
                acceptedSnapshotVersion, trimmed, lenBeforeTrim, lowWater);
    }

    /**
     * 脚本回包里的快照错误码；其他回包返回 {@code null}。
     */
    private static String snapshotErrorOf(String replyOutcome) {
        return switch (replyOutcome) {
            case "SNAPSHOT_STATE_INVALID", "SNAPSHOT_WRITE_FAILED", "SNAPSHOT_ROLLBACK_FAILED", "SNAPSHOT_STALE" ->
                    replyOutcome;
            default -> null;
        };
    }

    /**
     * 脚本回包的归档结局；快照错误已由调用方先行处理。
     */
    private static FrameStore.AppendOutcome appendOutcomeOf(String replyOutcome, boolean idempotent) {
        return switch (replyOutcome) {
            case "IDEMPOTENT" -> FrameStore.AppendOutcome.IDEMPOTENT;
            case "TERMINAL_IDEMPOTENT" -> FrameStore.AppendOutcome.TERMINAL_IDEMPOTENT;
            case "TERMINAL_CONFLICT" -> FrameStore.AppendOutcome.TERMINAL_CONFLICT;
            case "TERMINAL_AFTER" -> FrameStore.AppendOutcome.TERMINAL_AFTER;
            default -> idempotent ? FrameStore.AppendOutcome.IDEMPOTENT : FrameStore.AppendOutcome.APPENDED;
        };
    }

    private static String scriptText(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof byte[] bytes) {
            return org.apache.commons.codec.binary.StringUtils.newStringUtf8(bytes);
        }
        return String.valueOf(value);
    }

    private static byte[] scriptPayload(Object value) {
        String text = scriptText(value);
        return StringUtils.isEmpty(text) ? null : text.getBytes(StandardCharsets.UTF_8);
    }

    private AppendResult appendWithRetries(String runId, Map<String, Object> frame, String type, SeqSplit split,
                                           RunState state, String token, long ttlSeconds, int window, boolean forceRepair, long expectedEpoch,
                                           long exactSeq, int snapshotPlaceholders, String snapshotJson,
                                           String snapshotPlaceholder, long snapshotVersion) {
        int unknownReplyRetries = 0;
        for (int attempt = 1; attempt <= APPEND_ATTEMPTS; attempt++) {
            AppendAllocation allocation;
            try {
                allocation = allocateAndAppend(runId, state, token, split, ttlSeconds, window, forceRepair,
                        expectedEpoch, terminalIdentity(frame), exactSeq, snapshotPlaceholders, snapshotJson,
                        snapshotPlaceholder, snapshotVersion);
            } catch (Exception ex) {
                unknownReplyRetries++;
                if (unknownReplyRetries > 1) {
                    log.warn("event log archive result unknown after retry runId={} type={} (retried once, no further lock retry)",
                            runId, type, ex);
                    break;
                }
                log.warn("event log archive result unknown runId={} type={} attempt={} (retrying once with same token, exact-ID idempotency)",
                        runId, type, attempt, ex);
                forceRepair = true;
                continue;
            }
            if (allocation.snapshotError() != null) {
                return rejectSnapshot(runId, frame, type, allocation, exactSeq);
            }
            if (allocation.outcome() == FrameStore.AppendOutcome.TERMINAL_CONFLICT
                    || allocation.outcome() == FrameStore.AppendOutcome.TERMINAL_AFTER) {
                restoreRejectedSeq(frame, exactSeq);
                return new AppendResult(allocation.seq(), allocation.archivedPayload(), allocation.outcome());
            }
            if (allocation.seq() > 0L) {
                return deliverAppended(runId, frame, split, state, allocation, window, type);
            }
            forceRepair = true;
        }
        restoreRejectedSeq(frame, exactSeq);
        RedisDegradation.record(RedisDegradation.A7_FRAME_APPEND);
        if (state.appendFailureWarned.compareAndSet(false, true)) {
            log.warn("event log archive failed runId={} type={} (frame not archived/delivered, "
                    + "cursor not advanced; further same failures only counted)", runId, type);
        } else {
            if (log.isDebugEnabled()) {
                log.debug("event log archive failed runId={} type={} (already counted, no duplicate warning this turn)", runId, type);
            }
        }
        return AppendResult.skipped();
    }

    /**
     * 快照预检/写入/补偿失败不是可重试的网络故障：重试只会重复分配号并再次失败；明确失败、不交付。
     */
    private AppendResult rejectSnapshot(String runId, Map<String, Object> frame, String type,
                                        AppendAllocation allocation, long exactSeq) {
        restoreRejectedSeq(frame, exactSeq);
        if (isProvablyUnarchivedSnapshotFailure(allocation.snapshotError())) {
            // 候选被脚本在 XADD 前拒绝，或写入失败后补偿已删除刚追加的记录 ⇒ 本帧确定未归档。
            // 调用方（emitter 的可选 delta 检查点）可能立刻用普通落档重试并交付，
            // 因此这里<b>不</b>记 A7、也<b>不</b>声称"未交付"；只有真正不回退的调用方才算丢帧。
            if (log.isDebugEnabled()) {
                log.debug("ui snapshot candidate rejected before archive runId={} type={} outcome={} "
                                + "(frame not archived; caller may retry without candidate)",
                        runId, type, allocation.snapshotError());
            }
            return new FrameStore.AppendResult(0L, null, FrameStore.AppendOutcome.SNAPSHOT_REJECTED,
                    false, 0L, true);
        }
        RedisDegradation.record(RedisDegradation.A7_FRAME_APPEND);
        log.warn("ui snapshot materialization failed runId={} type={} outcome={} "
                        + "(frame not delivered; Redis scripts do not roll back, no success claimed)",
                runId, type, allocation.snapshotError());
        return AppendResult.snapshotMaterializationFailed();
    }

    /**
     * 已成功落档：必要时记录真实裁剪，回填最终号并交付归档原文。
     */
    private AppendResult deliverAppended(String runId, Map<String, Object> frame, SeqSplit split,
                                         RunState state, AppendAllocation allocation, int window, String type) {
        if (allocation.trimmed()) {
            noteRealTrim(runId, state, type, allocation, window);
        }
        byte[] body = allocation.archivedPayload() == null ? split.render(allocation.seq())
                : allocation.archivedPayload();
        frame.put(FIELD_SEQ, allocation.seq());
        return new AppendResult(allocation.seq(), body, allocation.outcome(),
                allocation.snapshotAccepted(), allocation.snapshotVersion());
    }

    private static void restoreRejectedSeq(Map<String, Object> frame, long exactSeq) {
        if (exactSeq > 0L) {
            frame.put(FIELD_SEQ, exactSeq);
        } else {
            frame.remove(FIELD_SEQ);
        }
    }

    /**
     * 候选失败是否<b>确定未归档</b>：脚本在 XADD 之前拒绝（stale / 快照键状态非法），
     * 或快照写入失败后 {@code XDEL} 补偿已成功删除刚追加的记录（脚本只在删除成功时返回
     * {@code SNAPSHOT_WRITE_FAILED}）。回滚失败与未知回包<b>不</b>属于此列 —— 无法证明原帧已撤销，
     * 调用方不得据此重试（否则可能产生两条记录）。
     */
    private static boolean isProvablyUnarchivedSnapshotFailure(String snapshotError) {
        return Objects.equals("SNAPSHOT_STALE", snapshotError)
                || Objects.equals("SNAPSHOT_STATE_INVALID", snapshotError)
                || Objects.equals("SNAPSHOT_WRITE_FAILED", snapshotError);
    }

    /**
     * 固定 run 幂等 HASH：{@code ai:xack:{c:<escaped-cid>}:<runId>}，token 为 field。
     */
    private static String ackKey(String runId) {
        return RunStore.runScopedKey(ACK_PREFIX, runId);
    }

    /**
     * 一次原子落档的回包；已归档原文用于同终帧幂等回执。
     *
     * <p>{@code snapshotError} 非空 = 快照预检/写入/补偿失败（不交付、不宣称成功）；
     * {@code snapshotAccepted} + {@code snapshotVersion} = 候选快照确认结果（供调用方决定是否采纳投影）。
     */
    private record AppendAllocation(long seq, boolean degraded, FrameStore.AppendOutcome outcome,
                                    byte[] archivedPayload, String snapshotError, boolean snapshotAccepted,
                                    long snapshotVersion, boolean trimmed, long lenBeforeTrim, long lowWater) {
    }

    /**
     * 产出本条落档用的负载：带工厂时由工厂就地截断/序列化（帧体已含号占位或最终号），
     * 否则由本类序列化帧体。失败只 WARN（该帧不落档，不抛给出帧线程）。
     */
    private byte[] producePayload(String runId, String type, Map<String, Object> frame,
                                  PayloadFactory payloadFactory) {
        if (payloadFactory != null) {
            byte[] payload = payloadFactory.payload(frame);
            if (payload == null) {
                log.warn("event log payload build failed runId={} type={} (frame not archived; invisible cross-instance)", runId, type);
            }
            return payload;
        }
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsBytes(frame);
        } catch (Exception ex) {
            log.warn("event log serialization failed runId={} type={} "
                    + "(frame not archived; invisible cross-instance)", runId, type, ex);
            return null;
        }
    }

    /**
     * 以<b>显式 ID {@code <seq>-0}</b> 落档；<b>不改号、不重分配</b>。
     *
     * <p>与分配序号写口共用 {@link #APPEND_BODY}：fence、同号同原文幂等、归档末帧终局门、
     * XADD、ack、TTL 与裁剪低水位均在同一 Lua 原子段内完成，不做 Java 预读后直写。
     * 同号不同原文、号被表尾越过、过期 fence、异终帧与终后普通帧均不新增归档。
     *
     * @return 落档号 + 归档字节；{@link AppendResult#skipped()} = 本次未落档
     */
    private AppendResult appendExact(String runId, Map<String, Object> frame, String type, long seq, byte[] payload,
                                     long ttlSeconds, int window, long expectedEpoch) {
        SeqSplit split = SeqSplit.of(payload, seq);
        if (split == null) {
            log.error("event log cannot locate explicit seq uniquely runId={} type={} seq={} (frame not archived)",
                    runId, type, seq);
            return AppendResult.skipped();
        }
        RunState state = state(runId);
        String token = UUID.randomUUID().toString();
        return appendWithRetries(runId, frame, type, split, state, token, ttlSeconds, window, false, expectedEpoch,
                seq, 0, "", "", 0L);
    }

    /**
     * 号占位处的切分：{@code head} 到 {@code "seq":} 之后，{@code tail} 从占位数字之后开始。
     */
    record SeqSplit(byte[] head, byte[] tail) {

        /**
         * 按<b>本次占位</b>切分负载；{@code null} = 定位不到<b>唯一</b>一处占位。
         *
         * <p>占位是每次出帧随机生成的 18 位数字，因此"同一帧里出现两次"只可能来自工厂产出的
         * 不是这份帧体（或负载被替换）。调用方据此<b>明确失败</b>，不退化。
         *
         * <p>要求唯一：多于一处的切分点会让"替换号"改错地方（帧体内容被破坏），
         * 因此调用方<b>明确失败</b>（该帧不落档），也不猜、不退化。
         */
        static SeqSplit of(byte[] payload, long placeholder) {
            String digits = Long.toString(placeholder);
            byte[] numberMarker = bytes("\"" + FIELD_SEQ + "\":" + digits);
            byte[] stringMarker = bytes("\"" + FIELD_SEQ + "\":\"" + digits + "\"");
            int numberIndex = uniqueIndexOf(payload, numberMarker);
            int stringIndex = uniqueIndexOf(payload, stringMarker);
            if ((numberIndex < 0) == (stringIndex < 0)) {
                // 两种形态都没有，或同时出现（无法证明唯一）：明确失败。
                return null;
            }
            if (numberIndex >= 0) {
                int tailStart = numberIndex + ArrayUtils.getLength(numberMarker);
                int headEnd = tailStart - StringUtils.length(digits);
                return new SeqSplit(Arrays.copyOfRange(payload, 0, headEnd),
                        Arrays.copyOfRange(payload, tailStart, ArrayUtils.getLength(payload)));
            }
            int headEnd = stringIndex + StringUtils.length(FIELD_SEQ) + 4;   // 到 "seq":" 的开引号之后
            int tailStart = headEnd + StringUtils.length(digits);            // 闭引号起留在 tail
            return new SeqSplit(Arrays.copyOfRange(payload, 0, headEnd),
                    Arrays.copyOfRange(payload, tailStart, ArrayUtils.getLength(payload)));
        }

        private static int uniqueIndexOf(byte[] payload, byte[] marker) {
            int index = indexOf(payload, marker, 0);
            if (index < 0 || indexOf(payload, marker, index + ArrayUtils.getLength(marker)) >= 0) {
                return -1;
            }
            return index;
        }

        /**
         * 把真号拼回去（归档字节 == 交付字节）。
         */
        byte[] render(long seq) {
            byte[] digits = bytes(String.valueOf(seq));
            int headLength = ArrayUtils.getLength(this.head);
            int digitsLength = ArrayUtils.getLength(digits);
            byte[] body = new byte[headLength + digitsLength + ArrayUtils.getLength(this.tail)];
            System.arraycopy(this.head, 0, body, 0, headLength);
            System.arraycopy(digits, 0, body, headLength, digitsLength);
            System.arraycopy(this.tail, 0, body, headLength + digitsLength, ArrayUtils.getLength(this.tail));
            return body;
        }

        String headText() {
            return org.apache.commons.codec.binary.StringUtils.newStringUtf8(this.head);
        }

        String tailText() {
            return org.apache.commons.codec.binary.StringUtils.newStringUtf8(this.tail);
        }

    }

    /**
     * 字节级子串查找（{@code from} 起步；{@code -1} = 未找到）。
     */
    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        int needleLength = ArrayUtils.getLength(needle);
        int haystackLength = ArrayUtils.getLength(haystack);
        if (needleLength == 0 || haystackLength - needleLength < from) {
            return -1;
        }
        for (int i = Math.max(0, from); i <= haystackLength - needleLength; i++) {
            boolean match = true;
            for (int j = 0; j < needleLength; j++) {
                if (haystack[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 只取一条 Stream 记录的 {@code frame} 字段原文（幂等比对用；不反序列化帧体）。
     */
    private static byte[] frameFieldOf(MapRecord<byte[], byte[], byte[]> record) {
        for (Map.Entry<byte[], byte[]> entry : record.getValue().entrySet()) {
            if (Objects.equals(FIELD_FRAME,
                    org.apache.commons.codec.binary.StringUtils.newStringUtf8(entry.getKey()))) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * 按序号回读（Stream 单源）。
     *
     * <p>
     * <b>Stream 侧按 entry ID 读差量</b>：落档用的是显式 ID {@code <seq>-0}，所以
     * {@code XRANGE key <afterSeq+1>-0 + COUNT 窗口} 拿到的<b>恰好</b>是 {@code seq > afterSeq} 的记录
     * ——完整（不依赖物理序与 seq 序一致）且代价 O(差量)。按 {@code 末号 − afterSeq} 估条数取尾时，
     * 一旦低号帧后到（跨实例并发出帧 / 降级号回退），它会被所有读者永久漏掉。
     * 下限用<b>闭区间 {@code afterSeq+1}</b>（不是 6.2 才支持的排他
     * {@code (afterSeq}）：目标部署 5.0.14 会拒绝排他区间，而拒绝会被折成空结果 ⇒ 0 帧。
     *
     * <p>
     * <b>ID 与 seq 一一对应</b>（显式 ID 恒定批）：落档只用 {@code <seq>-0}，被表尾越过时改的是
     * <b>号</b>而不是 ID 形态（见 {@link #append}）。因此流里不存在"ID 远大于 seq 的自动 ID 记录"，
     * 读取不必为此退化成整窗：下限 {@code <afterSeq+1>-0} 就是精确的差量边界。
     *
     * <p>
     * <b>空流与读失败</b>：两者返回值都是空列表（调用链只把"空"当"暂无差量"，抛异常会让
     * 挂起重连与唤醒补帧整体失败），但读失败一律 WARN 留痕（带 runId/区间/异常），
     * 不静默折成空 —— 否则"日志读不出来"会伪装成"没有新帧"。
     */
    @Override
    public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
        return readFromWithStatus(runId, afterSeq, limit).frames();
    }

    @Override
    public FrameStore.ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
        FrameStore.ReadResult stream = streamFramesAbove(runId, afterSeq);
        if (stream.degraded()) {
            // 结果可能仍非空（例如末号探测失败但 XRANGE 成功）——但它是"降级读"，不是完整差量。
            // 计数已在 streamTailSeq / streamFramesAbove 落；这里把信号继续传给调用方（API 层可拒绝）。
            if (log.isDebugEnabled()) {
                log.debug("event log delta read degraded runId={} afterSeq={} (read failure counted; result may be incomplete)", runId, afterSeq);
            }
        }
        List<Map<String, Object>> result = stream.frames();
        if (limit > 0 && CollectionUtils.size(result) > limit) {
            result = new ArrayList<>(result.subList(0, limit));
        }
        // truncated = "本次回放确实跳过了不可回放的区间"（来自真实裁剪低水位，不看号是否连续）。
        // 缺口区间 [trimmedFromSeq, trimmedToSeq] 一并带出：reattach 用 archive-from/archive-to 暴露。
        return new FrameStore.ReadResult(result, stream.degraded(), stream.truncated(), stream.trimmedFromSeq(),
                stream.trimmedToSeq());
    }

    /**
     * 回放元数据的廉价探测（I1）：末号（tail）+ 裁剪低水位，各一次命令，<b>不读正文帧</b>。
     *
     * <p>分页回放按 {@code readRawFrom} 从游标向前 COUNT 读取，不再"先取最新窗口再裁剪"，
     * 因此截断判据只认<b>真实裁剪低水位</b>（{@code ai:xtrim}）：{@code afterSeq+1 < 低水位}
     * 即"游标之后到低水位之前这一段不可回放"。没有水位 ⇒ 不下结论（与
     * {@link #streamFramesAbove} 同一口径，但不做窗口溢出推断 —— 分页从前往后读，不会跳过窗口）。
     */
    @Override
    public FrameStore.ReadResult replayMeta(String runId, long afterSeq) {
        StreamTail tail = streamTailSeq(runId);
        TrimWatermark watermark = trimWatermark(runId);
        if (!watermark.readable()) {
            return new FrameStore.ReadResult(List.of(), true, false, 0L, 0L);
        }
        boolean truncated = watermark.value() != null && afterSeq + 1L < watermark.value();
        long gapFrom = truncated ? afterSeq + 1L : 0L;
        long gapTo = truncated ? watermark.value() - 1L : 0L;
        if (!tail.ok()) {
            return new FrameStore.ReadResult(List.of(), true, truncated, gapFrom, gapTo);
        }
        return new FrameStore.ReadResult(List.of(), false, truncated, gapFrom, gapTo);
    }

    /**
     * Stream 差量读：<b>按条目</b>取 {@code seq > afterSeq} 的最近 {@code 窗口} 条（升序）。
     *
     * <p><b>为什么是闭区间 {@code (afterSeq+1)-0}</b>：排他下限（{@code (id}）是 Redis 6.2 的语法，
     * 目标部署 <b>5.0.14 会把 {@code (123-0} 当非法 stream ID 直接报错</b>（真实响应
     * {@code ERR Invalid stream ID specified as stream command argument}），报错被 catch 折成空 ⇒
     * 差量读 0 帧。记录 ID 恒为 {@code <seq>-0}（显式 ID，没有自动 ID），故
     * {@code ≥ (afterSeq+1)-0 ⇔ seq > afterSeq}，语义等价且 5.0 可用。
     *
     * <p><b>窗口按条目、不按 seq 区间</b>（Task 2 / I-2）：旧口径
     * {@code from = max(afterSeq, tailSeq − 窗口)} 把"条数窗口"当成"seq 区间" ——
     * 生产上<b>跳号是正常形态</b>（降级重试、遗留墙钟 ID、失败后重试），跳号时
     * {@code tailSeq − 窗口} 可能<b>越过仍然存在</b>的帧（读者永久缺帧），也可能落进空洞里
     * 误报"截断"。现在：
     * <ul>
     * <li><b>全量回放</b>（{@code afterSeq <= 0}）且读满一个窗口、窗口之外还有更晚的条目 ⇒
     *     给<b>最新窗口</b>（含终帧，M′ 口径）并置 {@code truncated}；</li>
     * <li><b>差量回放</b>（{@code afterSeq > 0}）⇒ 给<b>最近的</b>窗口（升序），剩下的下一拍继续
     *     （游标只推进到已交付处，因此不算截断）；</li>
     * <li>{@code truncated} 只在"游标早于<b>幸存窗口的第一条</b>（那一段确实不可回放）"或
     *     "全量回放被窗口截住"时为真 —— 都由<b>条目</b>判定，不看号是否连续。</li>
     * </ul>
     *
     * <p><b>窗口口径与写侧同源</b>（Redis 容量专项 A）：{@code 窗口}取自
     * {@link #effectiveWindow(String)}（条数窗口与字节预算推导出的等效窗口取小）。
     */
    private FrameStore.ReadResult streamFramesAbove(String runId, long afterSeq) {
        StreamTail tail = streamTailSeq(runId);
        int window = effectiveWindow(runId);
        // 截断只由<b>真实裁剪低水位</b>决定（见 {@link #XTRIM_PREFIX}）：没有水位 ⇒ 不下结论。
        TrimWatermark watermark = trimWatermark(runId);
        if (!watermark.readable()) {
            return new FrameStore.ReadResult(List.of(), true, false, 0L, 0L);
        }
        boolean truncated = watermark.value() != null && afterSeq + 1L < watermark.value();
        long gapFrom = truncated ? afterSeq + 1L : 0L;
        long gapTo = truncated ? watermark.value() - 1L : 0L;
        if (!tail.ok()) {
            if (afterSeq <= 0L) {
                // I-1：全量回放时末号未知且没有可读帧 —— 不能用"最旧窗口"冒充最新帧，宁可这一拍不回放。
                log.warn("event log tail unknown but full replay required runId={} "
                        + "(refusing to fall back to oldest window; returning degraded empty)", runId);
                return new FrameStore.ReadResult(List.of(), true, truncated, gapFrom, gapTo);
            }
            return new FrameStore.ReadResult(readRange(runId, afterSeq, window, true), true, truncated, gapFrom, gapTo);
        }
        if (tail.seq() <= afterSeq) {
            return new FrameStore.ReadResult(List.of(), false, false, 0L, 0L);
        }
        // <b>只读一次、不做 seq 减法</b>（Task 2 / I-2）：
        // 全量回放 ⇒ 直接读"最新窗口"（M′：含终帧；一次 XREVRANGE COUNT 窗口，不先 materialize 一份升序窗口）；
        // 差量读   ⇒ 读"最近的窗口"（升序），剩下的下一拍继续（游标只推进到已交付处）。
        List<Map<String, Object>> frames;
        if (afterSeq > 0L) {
            frames = readRange(runId, afterSeq, window, false);
        } else {
            // 全量回放：给最新窗口（M′），并按 <b>XLEN</b> 判断"更早的条目是否没返回"——
            // {@code MAXLEN ~} 是近似裁剪，流里可以比窗口多留 ~99 条：那 1..N 条既不在返回里、
            // 也没被物理裁掉（低水位不会记），只看水位就会把"最老几条静默缺"说成"完整"。
            NewestWindow newest = readNewestWindow(runId, window);
            frames = newest.frames();
            // 与 XLEN 比的是<b>读到的记录条数</b>（含坏损条目）：坏帧不得被算成"缺口"。
            long[] windowGap = newest.recordCount() == 0 ? null
                    : windowGapBelowHead(runId, newest.headId(), newest.recordCount());
            if (windowGap != null) {
                // 缺口取两个信号的<b>并集</b>：窗口外那段（windowGap）与更低的水位段
                // （"从 afterSeq+1 起就不可恢复"）。只报 windowGap 会把 archive-from 低估成
                // "窗口外首条"，前端据此少报一段本来也不可恢复的历史。
                truncated = true;
                gapFrom = gapFrom == 0L ? windowGap[0] : Math.min(gapFrom, windowGap[0]);
                gapTo = Math.max(gapTo, windowGap[1]);
            }
        }
        if (truncated) {
            // 可聚合观测：本次回放确实跳过了不可回放的区间（每次读只计一次；含义 = 有缺口，不是"读失败"）。
            RedisDegradation.record(RedisDegradation.C1_STREAM_REPLAY_GAP);
            if (log.isDebugEnabled()) {
                log.debug("event log replay skipping non-replayable range runId={} afterSeq={} gap={}..{} effective window={}", runId, afterSeq,
                        gapFrom, gapTo, window);
            }
        }
        return new FrameStore.ReadResult(frames, false, truncated, gapFrom, gapTo);
    }

    /**
     * 按序号读<b>归档原文</b>（{@code XRANGE <afterSeq+1>-0 + COUNT limit}，升序）。
     *
     * <p>返回的 {@code json} 就是落档时写入的 {@code frame} 字段原文（逐字节一致，不反序列化）；
     * {@code seq} 取记录的 {@code seq} 字段（缺失时回落 ID 毫秒段）。读失败返回空列表并 WARN + 计 A3：
     * 调用方按"这次补不到"处理（下一拍再补），不阻塞投递链。
     */
    @Override
    public List<FrameStore.RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
        List<FrameStore.RawFrame> out = new ArrayList<>();
        Range<String> range = afterSeq <= 0L
                ? Range.unbounded()
                : Range.from(Range.Bound.inclusive((afterSeq + 1) + "-0")).to(Range.Bound.unbounded());
        try {
            byte[] key = bytes(streamKey(runId));
            this.redis.execute((RedisCallback<Object>) connection -> {
                List<ByteRecord> records = connection.streamCommands().xRange(key, range,
                        org.springframework.data.redis.connection.Limit.limit().count(Math.max(1, limit)));
                if (records == null) {
                    return null;
                }
                for (ByteRecord record : records) {
                    byte[] raw = frameFieldOf(record);
                    if (raw != null) {
                        out.add(new FrameStore.RawFrame(seqFieldOf(record), org.apache.commons.codec.binary.StringUtils.newStringUtf8(raw)));
                    }
                }
                return null;
            });
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A3_FRAME_RANGE_READ, ex);
            log.warn("event log raw read failed runId={} afterSeq={} (treating as no delta, no retry)", runId, afterSeq, ex);
        }
        return out;
    }

    @Override
    public FrameStore.RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
        String start;
        try {
            start = StringUtils.isBlank(afterEntryId) || Objects.equals("-", afterEntryId)
                    ? "-" : successorStreamId(afterEntryId);
        } catch (RuntimeException ex) {
            log.warn("event log invalid physical cursor runId={} afterEntryId={}", runId, afterEntryId, ex);
            return new FrameStore.RawEntryPage(List.of(), true);
        }
        if (start == null) {
            return new FrameStore.RawEntryPage(List.of(), false);
        }
        List<FrameStore.RawEntryFrame> out = new ArrayList<>();
        Range<String> range = Objects.equals("-", start) ? Range.unbounded()
                : Range.rightUnbounded(Range.Bound.inclusive(start));
        try {
            byte[] key = bytes(streamKey(runId));
            this.redis.execute((RedisCallback<Object>) connection -> {
                List<ByteRecord> records = connection.streamCommands().xRange(key, range,
                        org.springframework.data.redis.connection.Limit.limit().count(Math.max(1, limit)));
                if (records == null) {
                    return null;
                }
                for (ByteRecord record : records) {
                    if (record == null || record.getId() == null) {
                        continue;
                    }
                    byte[] raw = frameFieldOf(record);
                    out.add(new FrameStore.RawEntryFrame(record.getId().getValue(), seqFieldOf(record),
                            raw == null ? null : org.apache.commons.codec.binary.StringUtils.newStringUtf8(raw)));
                }
                return null;
            });
            return new FrameStore.RawEntryPage(out, false);
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A3_FRAME_RANGE_READ, ex);
            log.warn("event log physical raw read failed runId={} afterEntryId={}", runId, afterEntryId, ex);
            return new FrameStore.RawEntryPage(List.of(), true);
        }
    }

    /**
     * Redis 5 兼容的物理 ID 后继；最大无符号 64 位两段 ID 没有后继。
     */
    static String successorStreamId(String id) {
        String value = StringUtils.trimToEmpty(id);
        int dash = Strings.CS.indexOf(value, "-");
        String millisText = StringUtils.substringBefore(value, "-");
        String sequenceText = dash < 0 ? "0" : StringUtils.substring(value, dash + 1);
        if (StringUtils.isEmpty(millisText) || StringUtils.isEmpty(sequenceText) || Strings.CS.indexOf(sequenceText, "-") >= 0
                || !millisText.chars().allMatch(ch -> ch >= '0' && ch <= '9')
                || !sequenceText.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
            throw new IllegalArgumentException("Invalid stream id " + id);
        }
        java.math.BigInteger max = java.math.BigInteger.ONE.shiftLeft(64).subtract(java.math.BigInteger.ONE);
        java.math.BigInteger millis = new java.math.BigInteger(millisText);
        java.math.BigInteger sequence = new java.math.BigInteger(sequenceText);
        if (millis.compareTo(max) > 0 || sequence.compareTo(max) > 0) {
            throw new IllegalArgumentException("Stream id exceeds unsigned 64-bit range: " + id);
        }
        if (sequence.compareTo(max) < 0) {
            return millis + "-" + sequence.add(java.math.BigInteger.ONE);
        }
        return millis.compareTo(max) < 0 ? millis.add(java.math.BigInteger.ONE) + "-0" : null;
    }

    private record TrimWatermark(Long value, boolean readable) {
    }

    /**
     * 归档裁剪低水位（{@code ai:xtrim}）：区分从未裁剪与读取失败。
     */
    private TrimWatermark trimWatermark(String runId) {
        try {
            String raw = this.redis.opsForValue().get(trimKey(runId));
            if (StringUtils.isBlank(raw)) {
                return new TrimWatermark(null, true);
            }
            long value = Long.parseLong(StringUtils.trim(raw));
            return new TrimWatermark(value > 0L ? value : null, true);
        } catch (Exception ex) {
            if (LogSampling.canAcquire("frame-archive-trim-read")) {
                log.warn("archive trim low-watermark read failed runId={} "
                        + "(treating as unreadable, not as never trimmed)", runId, ex);
            }
            return new TrimWatermark(null, false);
        }
    }

    /**
     * 升序取 {@code seq > afterSeq} 的最近 {@code window} 条（{@code XRANGE <afterSeq+1>-0 + COUNT 窗口}）。
     *
     * <p>用<b>闭区间 {@code afterSeq+1}</b> 而不是排他下限：{@code (id} 是 Redis 6.2 的语法，
     * 目标部署 5.0.14 会直接报错（报错被 catch 折成空 ⇒ 差量读 0 帧）。
     *
     * <p>读失败不抛（挂起重连 / 唤醒补帧不能被一次抖动打断），但 WARN + 计 A3：
     * 空结果 ≠ 读失败，两者必须可区分。
     *
     * @param degraded 读失败时返回给调用方的 degraded 位（末号未知路径为 true）
     */
    private List<Map<String, Object>> readRange(String runId, long afterSeq, int window, boolean degraded) {
        List<Map<String, Object>> out = new ArrayList<>();
        Range<String> range = afterSeq <= 0L
                ? Range.unbounded()
                : Range.from(Range.Bound.inclusive((afterSeq + 1) + "-0")).to(Range.Bound.unbounded());
        try {
            byte[] key = bytes(streamKey(runId));
            this.redis.execute((RedisCallback<Object>) connection -> {
                List<ByteRecord> records = connection.streamCommands().xRange(key, range,
                        org.springframework.data.redis.connection.Limit.limit().count(window));
                if (records == null) {
                    return null;
                }
                for (ByteRecord record : records) {
                    FrameRead frame = frameOf(record);
                    if (frame.isPresent()) {
                        out.add(frame.frame());
                    }
                }
                return null;
            });
        } catch (Exception ex) {
            // 读失败 ≠ 空流：返回值对调用链仍是"暂无差量"（抛异常会让整条订阅路径失败），
            // 但必须 WARN + 计数 —— 静默折成空会把"日志读不出来"伪装成"没有新帧"。
            RedisDegradation.record(RedisDegradation.A3_FRAME_RANGE_READ, ex);
            log.warn("event log read failed runId={} afterSeq={} (treating as no delta, no retry)", runId, afterSeq, ex);
            return out;
        }
        return out;
    }

    /**
     * 最新窗口：升序帧 + 窗口头那条记录的 ID（算缺口终点要用它往前看一条）+ <b>读到的记录条数</b>。
     *
     * <p>为什么要"记录条数"而不是 {@code frames.size()}：单条帧体坏损时 {@code frameOf} 会跳过它，
     * 于是"可解析帧数 &lt; 条目数"。拿可解析帧数去比 {@code XLEN} 会把"一条坏帧"误报成"归档被裁、
     * 有缺口"（假截断）。与 XLEN 比的必须是<b>读到的记录</b>。
     */
    private record NewestWindow(List<Map<String, Object>> frames, String headId, int recordCount) {
    }

    /**
     * 倒序取"最新 {@code window} 条"再翻成升序（全量回放要含末帧，M′）。
     */
    private NewestWindow readNewestWindow(String runId, int window) {
        List<Map<String, Object>> out = new ArrayList<>();
        String headId = null;
        int[] recordCount = new int[1];
        try {
            byte[] key = bytes(streamKey(runId));
            String[] holder = new String[1];
            this.redis.execute((RedisCallback<Object>) connection -> {
                List<ByteRecord> records = connection.streamCommands().xRevRange(key, Range.unbounded(),
                        org.springframework.data.redis.connection.Limit.limit().count(window));
                if (records == null) {
                    return null;
                }
                for (int i = CollectionUtils.size(records) - 1; i >= 0; i--) {
                    ByteRecord record = records.get(i);
                    recordCount[0]++;
                    FrameRead frame = frameOf(record);
                    if (frame.isPresent()) {
                        if (holder[0] == null) {
                            holder[0] = record.getId() == null ? null : record.getId().getValue();
                        }
                        out.add(frame.frame());
                    }
                }
                return null;
            });
            headId = holder[0];
        } catch (Exception ex) {
            RedisDegradation.record(RedisDegradation.A3_FRAME_RANGE_READ, ex);
            log.warn("event log newest window read failed runId={} (treating as no delta, no retry)", runId, ex);
        }
        return new NewestWindow(out, headId, recordCount[0]);
    }

    /**
     * 全量回放"还有条目没返回"的判定（<b>用 XLEN，不用 seq 猜</b>）：{@code XLEN > 返回条数}
     * ⇒ 最老的那些条目既不在返回里、也没被物理裁掉，必须如实报截断。
     *
     * <p>返回 {@code long[]{from, to}}（缺口含端点）：{@code from} = 最早未返回条目（流首条）的 seq，
     * {@code to} = 窗口头<b>之前那一条</b>的 seq（{@code XREVRANGE <headId> - COUNT 2} 的末位，O(1)）。
     * 读不出（抖动/无 ID）返回 {@code null}：不臆测、不报截断。
     */
    private long[] windowGapBelowHead(String runId, String headId, int returnedCount) {
        try {
            byte[] key = bytes(streamKey(runId));
            Long length = this.redis.execute((RedisCallback<Long>) connection -> connection.streamCommands().xLen(key));
            if (length == null || length <= returnedCount) {
                return null;
            }
            Long oldest = this.redis.execute((RedisCallback<Long>) connection -> {
                List<ByteRecord> records = connection.streamCommands().xRange(key, Range.unbounded(),
                        org.springframework.data.redis.connection.Limit.limit().count(1));
                return CollectionUtils.isEmpty(records) ? null : seqFieldOf(records.getFirst());
            });
            if (oldest == null || oldest <= 0L) {
                return null;
            }
            Long beforeHead = null;
            if (headId != null) {
                beforeHead = this.redis.execute((RedisCallback<Long>) connection -> {
                    List<ByteRecord> records = connection.streamCommands().xRevRange(key,
                            Range.<String>from(Range.Bound.unbounded()).to(Range.Bound.inclusive(headId)),
                            org.springframework.data.redis.connection.Limit.limit().count(2));
                    if (CollectionUtils.size(records) < 2) {
                        return null;
                    }
                    return seqFieldOf(records.get(1));
                });
            }
            long to = beforeHead != null && beforeHead > 0L ? beforeHead : oldest;
            return new long[]{oldest, Math.max(oldest, to)};
        } catch (Exception ex) {
            if (LogSampling.canAcquire("frame-archive-gap-probe")) {
                log.warn("event log full replay gap probe failed runId={} (no truncation reported)", runId, ex);
            }
            return null;
        }
    }

    @Override
    public long lastSeq(String runId) {
        return lastSeqIfKnown(runId).orElse(-1L);
    }

    @Override
    public OptionalLong lastSeqIfKnown(String runId) {
        StreamTail tail = streamTailSeq(runId);
        if (!tail.ok()) {
            // A4：末号探测失败不得折成 0（前端会把 0 当"全量回放"的锚点）；返回 empty 让端点回 503/degraded。
            return OptionalLong.empty();
        }
        return OptionalLong.of(tail.seq());
    }

    /**
     * Stream 末号 = 末尾 {@value #TAIL_PROBE} 条的<b>最大</b> {@code seq}（一次 {@code XREVRANGE COUNT n}）。
     *
     * <p>
     * 为什么不只读物理最后一条：当前 ID == seq，物理末位就是最大号；但<b>升级期</b>流里可能残留
     * 早期实现落的自动 ID 记录（ID 是墙钟，物理位次与号无关），此时末位未必是最大号。只读一条会把末号判小
     * —— 而末号是"读取下限夹取"（M′）与"号回退修复"的共同锚点。取末尾
     * {@value #TAIL_PROBE} 条的最大 {@code seq} 仍是一次往返、只解析 {@code seq} 字段、不做 JSON 反序列化。
     */
    private StreamTail streamTailSeq(String runId) {
        try {
            byte[] key = bytes(streamKey(runId));
            Long tail = this.redis.execute((RedisCallback<Long>) connection -> {
                List<ByteRecord> records = connection.streamCommands().xRevRange(key, Range.unbounded(),
                        org.springframework.data.redis.connection.Limit.limit().count(TAIL_PROBE));
                if (CollectionUtils.isEmpty(records)) {
                    return 0L;
                }
                long max = 0L;
                for (ByteRecord record : records) {
                    max = Math.max(max, seqFieldOf(record));
                }
                return max;
            });
            return new StreamTail(ObjectUtils.getIfNull(tail, 0L), true);
        } catch (Exception ex) {
            // A4：末号探测失败按"未知"表达（ok=false），不再伪装成"末号 0"。
            // 调用方据此区分"空流"与"读失败"；readFrom 会退化为不夹窗口的 XRANGE，而不是直接空。
            RedisDegradation.record(RedisDegradation.A4_FRAME_TAIL_READ, ex);
            log.warn("event log tail probe failed runId={} (tail unknown; read falls back to unclamped window)", runId, ex);
            return new StreamTail(0L, false);
        }
    }

    /**
     * 末号探测结果：{@code ok=false} = 读失败（末号未知），与"确实没有记录（seq=0, ok=true）"区分。
     */
    private record StreamTail(long seq, boolean ok) {
    }

    /**
     * 只取一条 Stream 记录的 {@code seq} 字段（不反序列化帧体）。
     */
    private static long seqFieldOf(MapRecord<byte[], byte[], byte[]> record) {
        for (Map.Entry<byte[], byte[]> entry : record.getValue().entrySet()) {
            if (Objects.equals(FIELD_SEQ,
                    org.apache.commons.codec.binary.StringUtils.newStringUtf8(entry.getKey()))) {
                return NumberUtils.toLong(
                        org.apache.commons.codec.binary.StringUtils.newStringUtf8(entry.getValue()), 0L);
            }
        }
        return 0L;
    }

    /**
     * 从一条 Stream 记录还原帧（字段 {@code frame} 是帧 JSON 原文；{@code seq} 兜底补齐）。
     */
    private FrameRead frameOf(MapRecord<byte[], byte[], byte[]> record) {
        byte[] raw = null;
        byte[] seq = null;
        for (Map.Entry<byte[], byte[]> entry : record.getValue().entrySet()) {
            String field = org.apache.commons.codec.binary.StringUtils.newStringUtf8(entry.getKey());
            if (Objects.equals(FIELD_FRAME, field)) {
                raw = entry.getValue();
            } else if (Objects.equals(FIELD_SEQ, field)) {
                seq = entry.getValue();
            }
        }
        if (raw == null) {
            return FrameRead.absent();
        }
        try {
            Map<String, Object> frame = AiJsonUtils.OBJECT_MAPPER.readValue(raw, new TypeReference<Map<String, Object>>() {
            });
            if (seq != null) {
                frame.putIfAbsent("seq", Long.parseLong(org.apache.commons.codec.binary.StringUtils.newStringUtf8(seq)));
            }
            return new FrameRead(true, frame);
        } catch (Exception ex) {
            if (LogSampling.canAcquire("frame-archive-entry-corrupt")) {
                log.warn("event log single entry corrupt (skipped)", ex);
            }
            return FrameRead.absent();
        }
    }

    private record FrameRead(boolean isPresent, Map<String, Object> frame) {
        private static FrameRead absent() {
            return new FrameRead(false, Map.of());
        }
    }

    // ── 容量治理（Redis 容量专项 A） ──────────────────────────────────────────

    /**
     * 载荷字节 → 本条落档可用的窗口（条）。<b>纯函数</b>，写侧读侧共用同一口径。
     *
     * <p>口径：{@code clamp(byte-budget ÷ (载荷 + 固定开销), 下限, 条数窗口)}。
     * 证明：此后每条记录 ≤ {@code 载荷 + 固定开销} ⇒ {@code 窗口 × 每条上界 ≤ byte-budget}
     * （{@code MAXLEN ~} 的近似裁剪还会多留几条，量级 ≤ 宏节点条数；取舍见
     * {@link #ENTRY_OVERHEAD_BYTES}）。
     *
     * <p><b>{@code byte-budget = 0} = 关闭字节治理</b>（只按条数窗口）：显式逃生门，
     * 不是"静默按 0 裁剪"（0 若参与除法会让窗口恒落下限）。
     */
    int windowForPayload(long payloadBytes) {
        long budget = byteBudget();
        if (budget <= 0L) {
            return this.streamWindow;
        }
        long perEntry = Math.max(0L, payloadBytes) + ENTRY_OVERHEAD_BYTES;
        long byBudget = budget / perEntry;
        if (byBudget >= this.streamWindow) {
            return this.streamWindow;
        }
        return (int) Math.max(minWindow(), byBudget);
    }

    /**
     * 本轮的读侧窗口（与写侧同源：用同一份"观察到的最大载荷"）；未见过落档 = 只按条数窗口。
     */
    private int effectiveWindow(String runId) {
        RunState state = this.runStates.get(bookkeepingId(runId));
        return windowForPayload(state == null ? 0L : state.observedPayloadBytes.get());
    }

    /**
     * 字节预算把窗口收窄时留痕（每 run 一次，与首条 WARN 同点）。
     *
     * <p>本方法只回答"容量治理是否在起作用"，<b>不</b>声称发生了裁剪：
     * <ul>
     * <li>{@link RedisDegradation#C1_STREAM_BYTE_CAP}：预算把窗口压到条数窗口以下（正常治理，
     * 代价 = 回放深度变小），每 run 记一次；</li>
     * <li>{@link RedisDegradation#C1_STREAM_BYTE_FLOOR}：预算连下限窗口都撑不住（
     * 单帧 &gt; 预算/下限）—— 保守界<b>兑现不了</b>，必须让运维看见（调 byte-budget 或查单帧超限）。</li>
     * </ul>
     * 真实裁剪由 {@link #noteRealTrim} 按"每次 XTRIM"另行计数与告警。
     */
    private void noteByteGovernance(String runId, RunState state, int window) {
        if (window >= this.streamWindow) {
            return;
        }
        long observedMax = state.observedPayloadBytes.get();
        long byBudget = byteBudget() / Math.max(1L, observedMax + ENTRY_OVERHEAD_BYTES);
        if (byBudget < minWindow()) {
            RedisDegradation.record(RedisDegradation.C1_STREAM_BYTE_FLOOR);
            if (state.byteFloorWarned.compareAndSet(false, true)) {
                log.warn("event log byte budget below minimum window runId={} budget={}B maxFrame={}B minWindow={} "
                                + "(keeping {} entries; bytes exceed budget; raise app.ai.stream.byte-budget or check frame limit)", runId, byteBudget(),
                        observedMax, minWindow(), window);
            }
            return;
        }
        // "窗口被收窄"是轮级事实：每 run 只记一次，且不得声称已经裁剪 —— 裁剪只发生在快照检查点
        // 被接受的落档上（见 noteRealTrim）。按帧计数会把"帧数"误读成"裁剪次数"。
        if (state.byteCapWarned.compareAndSet(false, true)) {
            RedisDegradation.record(RedisDegradation.C1_STREAM_BYTE_CAP);
            log.warn("event log replay window narrowed runId={} budget={}MiB maxFrame={}B window={} "
                            + "(count window {}): trimming happens at snapshot boundaries (no frames dropped by this append)",
                    runId, byteBudget() / (1024 * 1024), observedMax, window, this.streamWindow);
        }
    }

    /**
     * <b>真实裁剪</b>的观测：只有脚本确认"本次落档让幸存首条前移"才会调用。
     *
     * <p>计数按<b>裁剪次数</b>累加（不是帧数）；日志按轮限频（首条 WARN，其后 DEBUG），
     * 并携带脚本已有的流的长度/窗口/低水位/覆盖号，作为 backlog 的唯一观测面 ——
     * 不新增 health 指标，也不按 append 无界采样。
     */
    private void noteRealTrim(String runId, RunState state, String type, AppendAllocation allocation, int window) {
        RedisDegradation.record(RedisDegradation.C1_STREAM_TRIMMED);
        long trimmedEntries = Math.max(0L, allocation.lenBeforeTrim() - window);
        if (state.realTrimWarned.compareAndSet(false, true)) {
            log.warn("event log trimmed runId={} type={} seq={} window={} trimmedEntries={} lowWater={} "
                            + "coveredSeq={} (earlier frames no longer replayable; delta reads unaffected)",
                    runId, type, allocation.seq(), window, trimmedEntries, allocation.lowWater(),
                    allocation.seq());
        } else if (log.isDebugEnabled()) {
            log.debug("event log trimmed again runId={} type={} seq={} window={} trimmedEntries={} lowWater={}",
                    runId, type, allocation.seq(), window, trimmedEntries, allocation.lowWater());
        }
    }

    private long byteBudget() {
        AiProperties.Stream config = this.properties == null ? null : this.properties.getStream();
        return config == null ? 0L : config.getByteBudget();
    }

    /**
     * 下限窗口：不得把条数窗口放大（测试用的小窗口 8 仍是 8）。
     */
    private int minWindow() {
        return Math.min(MIN_WINDOW, this.streamWindow);
    }

    // ── 进程内簿记的生命周期（终态回收 / 到期与超上限清理） ──────────────────

    /**
     * 终态释放（{@link FrameStore#forget(String)}）：丢掉该轮的进程内簿记。
     *
     * <p>只清进程内状态，<b>不动 Redis</b>：归档与 {@code ai:seq} 仍在原有 TTL 下自然到期，
     * 之后的重挂/续跑按归档回放；簿记重建时按归档末号重锚，因此不会因回收而回退号。
     */
    @Override
    public void forget(String runId) {
        this.runStates.remove(bookkeepingId(runId));
    }

    /**
     * 进程内簿记的键：<b>身份段 + runId</b>。
     *
     * <p>簿记（降级号 / 观察到的最大帧载荷 / 告警位）是<b>按轮</b>的进程内加速态，
     * 两个租户的同名 runId 必须是两条：否则一方的字节预算、降级号会污染另一方
     * （同进程内最坏情况 = 另一租户的帧按本租户的窗口被裁）。
     */
    private static String bookkeepingId(String runId) {
        return TenantKeyScope.currentSegment() + runId;
    }

    /**
     * 当前进程内仍持有簿记的轮数（诊断/断言用）。
     */
    int trackedRuns() {
        return CollectionUtils.size(this.runStates);
    }

    /**
     * 取（必要时新建）本轮簿记并推进"最后触达"，顺带做一次到期清理（有节流）。
     */
    private RunState state(String runId) {
        long now = this.clock.getAsLong();
        RunState state = this.runStates.computeIfAbsent(bookkeepingId(runId), id -> new RunState(now));
        state.lastTouchMs = now;
        sweepIfDue(now);
        return state;
    }

    /**
     * 到期/超上限清理（有节流）：距上次清理不足 {@link #SWEEP_INTERVAL_MS} 且未超上限 ⇒ 直接返回。
     *
     * <p>清理动作只允许一拍执行（{@code lastSweepMs} 的 CAS），其余线程照常出帧 ——
     * 清理不是出帧的前置条件，绝不让它把写路径串行化。
     */
    private void sweepIfDue(long now) {
        long last = this.lastSweepMs.get();
        boolean overCap = CollectionUtils.size(this.runStates) > MAX_TRACKED_RUNS;
        if (!overCap && now - last < SWEEP_INTERVAL_MS) {
            return;
        }
        if (!this.lastSweepMs.compareAndSet(last, now)) {
            return;
        }
        sweepIdle(now);
    }

    /**
     * 清掉"归档已到期"的簿记，并把总量压回 {@link #MAX_TRACKED_RUNS}。
     *
     * <p>两条界：
     * <ol>
     * <li><b>到期</b>：最后触达早于 session TTL（= 归档键的 TTL）⇒ 该轮的帧/序号键已过期，
     * 进程内簿记（降级号、观察到的最大载荷、告警位）不再有任何读者；</li>
     * <li><b>硬上限</b>：仍超过 {@link #MAX_TRACKED_RUNS} 时按最后触达时刻从旧到新淘汰 ——
     * 取号正确性不依赖这些簿记（锚点在 Redis），被淘汰的轮下一帧会按归档末号重锚。</li>
     * </ol>
     */
    void sweepIdle(long nowMs) {
        long retentionMs = retentionMs();
        if (retentionMs > 0L) {
            this.runStates.entrySet().removeIf(entry -> nowMs - entry.getValue().lastTouchMs > retentionMs);
        }
        int overflow = CollectionUtils.size(this.runStates) - MAX_TRACKED_RUNS;
        if (overflow <= 0) {
            return;
        }
        List<Map.Entry<String, RunState>> byAge = new ArrayList<>(this.runStates.entrySet());
        byAge.sort((left, right) -> Long.compare(left.getValue().lastTouchMs, right.getValue().lastTouchMs));
        for (int i = 0; i < overflow && i < CollectionUtils.size(byAge); i++) {
            Map.Entry<String, RunState> eldest = byAge.get(i);
            this.runStates.remove(eldest.getKey(), eldest.getValue());
        }
    }

    /**
     * 簿记的保留时长 = 归档键的 TTL（归档没了，簿记也就没有读者）。
     */
    private long retentionMs() {
        return ttl().toMillis();
    }

    // ── 内部 ────────────────────────────────────────────────────────────────

    /**
     * 降级号（Redis 取号失败期间的进程内单调兜底）：首次使用时按
     * {@code max(归档末号, ai:seq)} 锚定，之后只增。
     *
     * <p>锚定用 CAS({@link RunState#UNINITIALIZED} → 锚点)，并发首次降级不会重复读归档。
     * <b>{@code ai:seq} 必须计入</b>：它记着"已经发出、还没落档"的号（出帧与落档之间本就不是原子的），
     * 只按归档末号锚定会把降级期的第一个号发成"已发出但未落档"的那个号 —— 复用已发 seq。
     * 读 {@code ai:seq} 失败（降级期常见）时退回归档末号，行为不变。
     * 该锚点也参与 {@link #repairRollback} 的抬号（恢复后的 Redis 号必须跳过降级期发出的号）。
     */
    private long nextFallbackSeq(String runId) {
        RunState state = state(runId);
        if (state.fallbackSeq.get() == RunState.UNINITIALIZED) {
            long anchor = Math.max(Math.max(0L, lastSeq(runId)), issuedSeqOf(runId));
            state.fallbackSeq.compareAndSet(RunState.UNINITIALIZED, anchor);
        }
        return state.fallbackSeq.incrementAndGet();
    }

    /**
     * {@code ai:seq} 的当前值（已发放的最大号；读不到 = 0，降级期按归档末号锚定）。
     */
    private long issuedSeqOf(String runId) {
        try {
            String raw = this.redis.opsForValue().get(seqKey(runId));
            return Math.max(0L, NumberUtils.toLong(ObjectUtils.getIfNull(raw, "0"), 0L));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("issued-seq-read-failed")) {
                log.warn("issued seq read failed runId={} (treated as 0; archive tail used)", runId, ex);
            }
            return 0L;
        }
    }

    @NonNull
    private Duration ttl() {
        return this.properties.getEffectiveSessionContentTtl();
    }

    private static long seqOf(Map<String, Object> frame) {
        Long seq = com.example.configmgr.common.jackson.JsonValues.longValue(frame.get("seq"));
        return seq == null ? 0L : seq;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

}
