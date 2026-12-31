package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.LogRateLimits;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.util.concurrent.MoreExecutors;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 带 epoch 的 Redis 租约（设计稿 §2.2）——B3 续跑权 fencing 与 L1 资源互斥的<b>共同原语</b>。
 *
 * <h2>语义</h2>
 * <ul>
 * <li><b>值 = {@code <epoch>|<owner>}</b>：号来自<b>与租约键同槽</b>的计数器
 * （{@code ai:lease:epoch:{<tenantId>:<userId>}:run:<runId>}，见 {@link #EPOCH_PREFIX} / {@link #epochKeyFor}），
 * {@code INCR} 与 {@code SET} 在<b>同一条 Lua</b> 里完成 —— 号与占用必然同序
 * （取号若在脚本外，迟到者可能用比 fence 更小的号占住租约 ⇒ 这一轮永久 500、无自愈）。
 * 号跨进程单调由 Redis 的 {@code INCR} 保证，不依赖墙钟，也不依赖任何"每族一个号"的假设
 * —— 全仓的 epoch 比较只发生在<b>同一个 run 内</b>（{@code fence ≤ epoch}），所以 per-run 计数器语义等价；</li>
 * <li><b>抢</b>（{@link #tryAcquire} / {@link #acquireFenced}）：<b>三键</b> Lua（租约 / 计数器 / fence）
 * 内 {@code GET} → 命中<b>有效</b>现值（epoch ≥ fence）则原样返回（Java 侧据 owner 判
 * "可重入 / 占用拒"）并顺手补齐计数器，<b>不写 fence</b>；命中<b>陈旧</b>现值（epoch &lt; fence）或无现值则
 * {@code INCR} 取号、必要时抬到 {@code fence+1}，同一脚本把 fence 推到新 epoch（与计数器同 TTL）
 * 再 {@code SET PX} 租约 —— 新租约创建成功即围栏旧 owner（旧 owner 不再等到新 owner 首写才失败）。
 * 整段是一个原子步（计数器先死也能自愈）；无 hash tag 的租约（资源锁）走单键变体 + 脚本外取号
 * （它们的 epoch 不参与 fencing）；</li>
 * <li><b>续</b>（{@link #isRenewed}）与<b>放</b>（{@link #isReleased}）：Lua 内 {@code GET} 比对
 * {@code <epoch>|<owner>} 后再 {@code PEXPIRE} / {@code DEL}。这正是
 * {@code ResumeService#releaseResumeLock}（GET → Java 比对 → DEL）缺陷的根治点：
 * 比对与删除之间租约可能已过期并被别的实例重抢，非原子实现会<b>删掉别人的租约</b>；</li>
 * <li><b>不可确认</b>：Redis 不可用时 {@code tryAcquire} 返回 {@link AcquireOutcome#UNAVAILABLE}
 * 并让 {@code leaseOk=false}，保留与 HELD_ELSEWHERE 的可区分语义；消费者必须失败关闭，
 * 只有显式无 Redis 的 legacy 装配才可使用进程内互斥；</li>
 * <li><b>续租调度</b>（{@link #markDriving}）：内置<b>小型有界调度池</b>（固定 2~4 条线程，
 * {@link java.util.concurrent.ScheduledThreadPoolExecutor}，随 Bean 销毁关闭）按 {@code app.ai.lease.renew-interval}（默认 10s）续租，
 * 直到 {@link #isReleased}；单条慢命令只占一条线程，不会让其它轮次的续租跟着过期。
 * 续租<b>确定丢租</b>（脚本判 {@code <epoch>|<owner>} 不匹配）才放弃进程内视图；设施不可确认
 * （{@link RenewOutcome#UNAVAILABLE}）保留视图并转只读，下一拍重试。</li>
 * </ul>
 *
 * <h2>所有权口径：谁创建谁释放，重入不释放</h2>
 * 抢租的返回值带 {@code created} 标志（{@link AcquireResult#created()}）：只有<b>真正在 Redis 里
 * 建出这一任</b>的调用方才有释放权与"交调度器续租"的责任。命中现值的一方（同主重入、进程内视图短路）
 * 拿到的只是"我也持有"这一事实 —— 它释放会把<b>创建者</b>的租约删掉，进而让创建者的 fencing 写
 * 全部退化成 plain SET（fence 键不再推进）。用"抢占前 epoch 是多少"来推断创建者身份是错的：
 * 并发同主双抢时两边读到的是同一个前置状态，推断必然同形。
 *
 * <h2>运维前提</h2>
 * <ul>
 * <li><b>run 租约</b>：号源是 per-slot 计数器，<b>三键脚本会在取号时与 fence 对账</b>
 * （{@code epoch = max(INCR, fence + 1)}），并在创建新租约的同一脚本把 fence 推到该 epoch
 * （见 {@link #ACQUIRE_SCRIPT}）⇒ 计数器先过期、
 * 被 maxmemory 淘汰、甚至迁移时没搬，下一次 acquire 都会自愈。因此
 * <b>不再需要</b>"某个全局键必须 noeviction"这条硬约束，也<b>不需要</b>预置任何全局 epoch；</li>
 * <li><b>资源锁</b>：仍用旧全局键 {@link #EPOCH_KEY}。它只作 token 的可读编号，不参与比较，
 * 因此即便被淘汰也不会让任何写回失去保护。</li>
 * </ul>
 *
 * <h2>进程内视图</h2>
 * {@link #heldEpoch} 是"本进程认为自己持有的租约"，只作<b>短路</b>与 fencing 写判据：
 * 可重入因此不会重复 {@code SET}（L3）。写权限本身由 {@link #authority} 的四态给出
 * （{@code HELD / LOST / UNAVAILABLE / NEVER_HELD}），{@code RunStore.save} 不再按
 * {@code epoch == 0} 判"可 plain 写"。视图与 Redis 真值冲突时以 Redis 为准（脚本返回值覆盖视图）。
 *
 * <h2>owner 维度</h2>
 * 租约的持有者不再隐含"＝实例标识"：{@link #acquire(String, Duration, String)} 允许调用方显式给出
 * owner（L1 资源互斥按<b>任务/作业</b>记主，同一实例内两个不同的业务持有者必须能区分）。
 * 进程内视图与续租表按 {@code key + "\0" + owner} 记账 —— 同一个 Redis 键上，<b>不同 owner 是不同租约</b>
 * （后者 OCCUPIED / {@link AcquireOutcome#HELD_ELSEWHERE}），同一个 owner 才是重入。
 * owner 缺省的旧方法全部等价于 {@code owner = instanceId}，语义不变。
 */
@Slf4j
@Component
public class LeaseService {

    /**
     * 旧<b>全局</b>取号键：<b>不再参与 fencing</b>。
     *
     * <p>它只服务"没有 hash tag、也不需要同槽"的租约（{@code ai:lock:task|job:*} 资源锁）——
     * 这些租约的 epoch 只作 token 的一部分（续/放按整值比对），从不与任何 fence 比大小，
     * 所以"取号在脚本外"留下的乱序窗口对它们无害。
     * 带 tag 的租约（run 租约）改用 {@link #EPOCH_PREFIX} 下与租约键<b>同槽</b>的计数器。
     *
     * <p>它用于运维可观测（一眼看到"总发放量"）；<b>不许</b>再被当作
     * fencing 的号源 —— 号一旦与 fence 不同槽/不同源，就会出现"晚到者号更小"的卡死。
     */
    public static final String EPOCH_KEY = "ai:lease:epoch";

    /**
     * <b>per-slot</b> 取号键前缀：{@code ai:lease:epoch:{<t>:<u>}:run:<runId>}
     * （{@code epochKeyFor} 按租约键显式解析出的 tenant/user/runId 拼出，不再由 hash tag 推导；
     * 同用户不同 run 各自独立计数器）。
     *
     * <p>键名与租约键<b>同槽</b>（Cluster 下才能放进同一条 {@code EVAL}），于是 {@code INCR} 与
     * {@code SET} 回到<b>同一个原子步</b>：号与占用必然同序，
     * "取号后被挂起、醒来用更小的号占住租约"这个窗口在结构上不再存在。
     */
    public static final String EPOCH_PREFIX = "ai:lease:epoch:";

    /**
     * 脚本分派标记（测试替身按它分派；见 {@code FakeLeaseRedis}）。
     */
    static final String ACQUIRE_MARK = "LEASE_ACQUIRE";

    /**
     * 无 tag 资源锁的抢租标记：取号在脚本外（全局计数器），与带 fence 的三键脚本区分。
     */
    static final String ACQUIRE_UNTAGGED_MARK = "LEASE_ACQUIRE_UNTAGGED";

    static final String RENEW_MARK = "LEASE_RENEW";

    static final String RELEASE_MARK = "LEASE_RELEASE";

    /**
     * 抢：<b>三键一条 Lua</b>（KEYS = 租约键 / 计数器 / fence，三者同槽）。
     *
     * <h2>为什么必须三键</h2>
     * 两键版（租约+计数器）挡住了"取号与占用不同序"，但挡不住<b>计数器比 fence 先死</b>：
     * {@code fence} 会被每笔 {@code save} 的 {@code FENCED_SET} 反复续期，计数器只有取号/读侧才被动到
     * ⇒ 长跑 26h 或 maxmemory 淘汰后，计数器从 1 重来，残留 fence（比如 40）把这一轮<b>永久拒写</b>。
     * 把 fence 拉进同一个原子步，脚本就能在取号时对账（"号至少要比 fence 大"），
     * 于是 TTL 差、淘汰、重入、迁移预置这四类入口一次消掉。
     *
     * <h2>语义</h2>
     * <ol>
     * <li><b>命中的是有效租约</b>（现值 epoch ≥ fence）：原样返回（Java 侧按 owner 判"同主重入 /
     * 他主占用"），<b>不推进</b>号，<b>也不写 fence</b>；同时把计数器补到 ≥ 该 epoch 并刷新它的
     * TTL —— 计数器若已过期，这次重入就把它救回来（否则下一次真正的取号仍从 1 起）；</li>
     * <li><b>无租约 / 陈旧租约</b>（现值 epoch &lt; fence，本来就写不进去）：{@code INCR} 取号，
     * 若仍 ≤ fence 则抬到 {@code fence+1} 并写回计数器；同一脚本内把 fence 原子推到新 epoch
     * （与计数器同 TTL），再写新租约。⇒ 新租约创建成功的那一刻旧 owner 即被围栏，不再等首写；
     * 陈旧租约被新号替换，有效高号租约永远不会被覆盖（它走第 1 条）；</li>
     * <li><b>fence / 计数器缺失</b>：都按 0 处理（{@code tonumber(...) or 0}），全新一轮从 1 起；</li>
     * <li><b>SET 失败</b>（OOM 等）：Lua 无回滚，号已推进 —— 只跳号，不影响单调性（下一位取号更大）。
     * fence 先于租约写入：租约 SET 失败时旧 owner 保持被围栏（fail-closed），不会留下"新租约已建、
     * fence 未推进"的可写窗口。</li>
     * </ol>
     *
     * <p>返回值末段是<b>本次是否由我创建</b>（{@code |1} 创建 / {@code |0} 命中现值）——
     * 这是"谁创建谁释放"的唯一判据：GET 命中（含同主重入）的一方<b>没有</b>释放权。
     *
     * @param KEYS[1] 租约键
     * @param KEYS[2] 与 KEYS[1] 同槽的计数器键
     * @param KEYS[3] 与 KEYS[1] 同槽的 fence 键（{@code ai:fence:run:{<tenantId>:<userId>}:run:<runId>}）
     * @param ARGV[1] owner
     * @param ARGV[2] 租约 TTL（毫秒）
     * @param ARGV[3] 计数器 TTL（毫秒；与 fence 同寿，见 {@code RunStore} 的续期面）
     */
    private static final RedisScript<String> ACQUIRE_SCRIPT = new DefaultRedisScript<>("""
            -- LEASE_ACQUIRE
            local current = redis.call('GET', KEYS[1])
            local fence = tonumber(redis.call('GET', KEYS[3])) or 0
            if current then
              local sep = string.find(current, '|', 1, true)
              local curEpoch = sep and tonumber(string.sub(current, 1, sep - 1)) or 0
              if curEpoch >= fence then
                local counter = tonumber(redis.call('GET', KEYS[2])) or 0
                if counter < curEpoch then
                  redis.call('SET', KEYS[2], tostring(curEpoch))
                end
                redis.call('PEXPIRE', KEYS[2], ARGV[3])
                return current .. '|0'
              end
            end
            local epoch = redis.call('INCR', KEYS[2])
            if epoch <= fence then
              epoch = fence + 1
              redis.call('SET', KEYS[2], tostring(epoch))
            end
            redis.call('PEXPIRE', KEYS[2], ARGV[3])
            -- 新租约创建即抬 fence（与计数器同 TTL）：旧 owner 从这一刻起失败关闭，
            -- 不再等新 owner 首写。先写 fence 再写租约：SET 失败时宁可旧主被围栏，
            -- 也不留"新租约已建、fence 未推进"的窗口。
            redis.call('SET', KEYS[3], tostring(epoch), 'PX', ARGV[3])
            local value = tostring(epoch) .. '|' .. ARGV[1]
            redis.call('SET', KEYS[1], value, 'PX', ARGV[2])
            return value .. '|1'
            """, String.class);

    /**
     * 抢：<b>无 tag 的资源锁</b>（{@code ai:lock:task|job:*} 等，无 fence）—— 单键 GET/SET，
     * 取号在 Java 侧走全局计数器。
     *
     * <p>这类租约的 epoch <b>只作 token 的一部分</b>（续/放按 {@code <epoch>|<owner>} 整值比对），
     * 全仓没有任何地方拿它与 fence 比大小，所以"号与占用不同序"不产生卡死面；它们的键没有 tag
     * （按设计不加），与全局计数器天然不同槽 —— 放进同一条 {@code EVAL} 就是 CROSSSLOT。
     * 带 tag 的键属于 run 租约，必须带 fence 走
     * {@link #acquireFenced(String, String, Duration, String)}；无 fence 会被显式拒绝。
     */
    private static final RedisScript<String> ACQUIRE_UNTAGGED_SCRIPT = new DefaultRedisScript<>("""
            -- LEASE_ACQUIRE_UNTAGGED
            local current = redis.call('GET', KEYS[1])
            if current then
              return current .. '|0'
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            return ARGV[1] .. '|1'
            """, String.class);

    /**
     * 续：现值 = {@code <epoch>|<owner>} 才 PEXPIRE（比对与续期同一个原子步）。
     */
    private static final RedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>("""
            -- LEASE_RENEW
            local current = redis.call('GET', KEYS[1])
            if (not current) or current ~= ARGV[1] then
              return 0
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return 1
            """, Long.class);

    /**
     * 校验：现值仍是 {@code <epoch>|<owner>} 才 1（一次往返；只读，不改 TTL/不改值）。
     */
    private static final RedisScript<Long> VERIFY_SCRIPT = new DefaultRedisScript<>("""
            -- LEASE_VERIFY
            local current = redis.call('GET', KEYS[1])
            if current == ARGV[1] then
              return 1
            end
            return 0
            """, Long.class);

    /**
     * 放：现值 = {@code <epoch>|<owner>} 才 DEL（错 epoch 不删别人的租约）。
     */
    private static final RedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>("""
            -- LEASE_RELEASE
            local current = redis.call('GET', KEYS[1])
            if (not current) or current ~= ARGV[1] then
              return 0
            end
            redis.call('DEL', KEYS[1])
            return 1
            """, Long.class);

    private static final RedisScript<Long> NEXT_EPOCH_SCRIPT = new DefaultRedisScript<>("""
            local epoch = redis.call('INCR', KEYS[1])
            local now = redis.call('TIME')
            local floor = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            if epoch < floor then
              epoch = floor
              redis.call('SET', KEYS[1], epoch)
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[1])
            return epoch
            """, Long.class);

    /**
     * 抢租的三态结论：{@code ACQUIRED} 拿到；{@code HELD_ELSEWHERE} 别人持有；
     * {@code UNAVAILABLE} 设施不可用（Redis 宕机/超时）。
     *
     * <p>为什么必须区分后两者：{@code HELD_ELSEWHERE} 的语义是"这一轮已经有主，我什么都不该做"；
     * {@code UNAVAILABLE} 只表示"共享状态不可确认"，不授权本地互斥继续；消费者在各自业务边界失败关闭。
     */
    public enum AcquireOutcome {

        ACQUIRED, HELD_ELSEWHERE, UNAVAILABLE

    }

    /**
     * 抢租结论（{@code lease} 仅 {@code ACQUIRED} 时非空）。
     *
     * @param created <b>本次是否由我创建</b>这份租约（Redis 里那次 {@code INCR + SET} 是我做的）。
     *                {@code false} = 命中现值（同主重入，或进程内视图短路）——<b>没有释放权</b>：
     *                所有权口径是"谁创建谁释放，重入不释放"。用"epoch 变了没变"来推断是错的
     *                （并发同主双抢时两边都会看到"变了/没变"同形，败方据此还租会删掉胜方的租约）。
     */
    public record AcquireResult(AcquireOutcome outcome, Lease lease, boolean created) {

        public AcquireResult {
            if (lease != null) {
                lease = lease.withCreated(created);
            }
        }

        /**
         * 持有值已知但不需要创建者身份时：{@code created=false}，即"没有释放权"。
         */
        public AcquireResult(AcquireOutcome outcome, Lease lease) {
            this(outcome, lease, false);
        }

        /**
         * 是否拿到（含可重入）。
         */
        @JsonIgnore
        public boolean isAcquired() {
            return this.outcome == AcquireOutcome.ACQUIRED;
        }

    }

    /**
     * 归属校验三态：{@code HELD} 仍持有；{@code LOST} 已被接管/过期；{@code UNAVAILABLE} 设施不可用。
     */
    public enum Hold {

        HELD, LOST, UNAVAILABLE

    }

    /**
     * 续租三态（续租 fencing 收口批）：{@code RENEWED} 续到了；{@code LOST} <b>确定</b>丢租
     * （Lua 返回 0：现值已不是自己那一任）；{@code UNAVAILABLE} 设施不可用（异常，不知道还在不在）。
     *
     * <p>三者必须分开：{@code LOST} 是"别人已经接管，再写就是覆盖新主人"，{@code UNAVAILABLE}
     * 是"这一拍问不出来"。两者都要求<b>停止推进</b>（只读），但恢复路径不同：
     * 前者要重新抢租，后者下一拍续上即可复工。
     */
    public enum RenewOutcome {

        RENEWED, LOST, UNAVAILABLE

    }

    /**
     * <b>写权限的权威判定</b>：{@link com.example.configmgr.ai.run.RunStore#save}
     * 与出帧/认领/台账的唯一判据。
     *
     * <h2>为什么不能用 {@code epoch == 0} 判"可写"</h2>
     * epoch=0 同时表示两件相反的事：<b>从未持租</b>（单实例/降级/首轮）与<b>持过但已丢租</b>
     * （续租返回 0 后进程内视图被清）。把两者都当"无租约 ⇒ plain SET"时，丢租的 A
     * 能把自己迟到的终态盖到新主人 B 的 DONE 上 —— fencing 在最后一笔写回处失效。
     *
     * <h2>四态</h2>
     * <ul>
     * <li>{@link #HELD}：仍持租 ⇒ 按 epoch 走 fence 写；</li>
     * <li>{@link #LOST}：确定丢租 ⇒ <b>只读</b>（停快照写/取号落档/新工具认领/终帧）；</li>
     * <li>{@link #UNAVAILABLE}：设施异常，无法确认 ⇒ <b>只读不推进</b>（恢复后可回到 HELD）；</li>
     * <li>{@link #NEVER_HELD}：本进程从未持有这一轮，且设施能自证正常 ⇒ 原普通写。</li>
     * </ul>
     */
    public enum LeaseAuthority {

        HELD, LOST, UNAVAILABLE, NEVER_HELD;

        /**
         * 是否必须停止推进（丢租或无法确认）。
         */
        @JsonIgnore
        public boolean isReadOnly() {
            return this == LOST || this == UNAVAILABLE;
        }

    }

    /**
     * 恒真存活判据（{@link #markDriving(Lease)} 的默认口径：调用方自己负责在合适的时候 release）。
     */
    private static final BooleanSupplier ALWAYS_ALIVE = () -> true;

    /**
     * 存活判据的降频间隔（按续租拍数计）：每 N 拍才真的执行一次调用方判据。
     *
     * <p>为什么可以降频：判据通常是"读一次快照/状态"（{@code isSnapshotNotTerminal}），而续租本身
     * 每 {@code renew-interval}（10s）就发生一次 —— 每拍都判是多付一份读。轮次收尾后最迟
     * {@code N × renew-interval}（默认 30s）就会停续租并归还租约：这里<b>只影响"主动归还"的时点</b>，
     * 与租约 TTL（默认 30s）同量级；即便判据延后一拍，租约自然到期同样能让接管发生，
     * 不会把已收尾的轮永远续着。<b>续租本身不降频</b>：判据只决定"还要不要续"，绝不替代续租。
     */
    private static final int ALIVE_CHECK_EVERY_TICKS = 3;

    /**
     * 一份已到手的租约：{@code key} + 号 + 主人；{@code created} 只绑定本句柄的释放权，
     * 不进入 Redis token、值相等性或 JSON。
     */
    public record Lease(String key, long epoch, String owner, @JsonIgnore boolean created) {

        /**
         * 直接构造和普通 token 调用共用的入口。
         */
        public Lease(String key, long epoch, String owner) {
            this(key, epoch, owner, true);
        }

        private Lease withCreated(boolean created) {
            return this.created == created ? this : new Lease(this.key, this.epoch, this.owner, created);
        }

        /**
         * Redis 里的值形态（续/放/比对都用它）。
         */
        public String token() {
            return this.epoch + "|" + this.owner;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            return other instanceof Lease that && this.epoch == that.epoch && Objects.equals(this.key, that.key)
                    && Objects.equals(this.owner, that.owner);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.key, this.epoch, this.owner);
        }

    }

    /**
     * 续租调度缝（默认实现 = 小型有界 {@link java.util.concurrent.ScheduledThreadPoolExecutor}）。
     *
     * <p>之所以是接口而不是直接捏一个 executor：续租是"到点才发生"的行为，用例要断言
     * "按 10s 的间隔续一次、release 之后不再续"，只能靠可控 tick（真线程要 sleep 真实时间，
     * 慢且不稳）。生产路径不受影响：默认实现就是 {@code scheduleAtFixedRate}。
     */
    public interface RenewScheduler {

        AutoCloseable schedule(Runnable task, Duration interval);

    }

    private final StringRedisTemplate redis;

    private final AiProperties properties;

    private final RenewScheduler scheduler;

    /**
     * 自有续租执行器关闭时等待在飞续租收尾的上界（毫秒）。
     */
    private static final long RENEW_EXECUTOR_SHUTDOWN_MILLIS = 2_000L;

    private final ScheduledExecutorService ownExecutor;

    private final String instanceId;

    @Autowired(required = false)
    private volatile ResumeNotifyListener resumeNotifyListener;

    void setResumeNotifyListenerForTest(ResumeNotifyListener listener) {
        this.resumeNotifyListener = listener;
    }

    private void notifyResumeRegister(Lease lease, TenantUser identityHint) {
        ResumeNotifyListener listener = this.resumeNotifyListener;
        if (listener == null || lease == null || lease.key() == null) {
            return;
        }
        RunKeyScope.RunRef ref = RunStore.runRefFromLeaseKey(lease.key());
        if (ref == null) {
            return;
        }
        TenantUser identity = identityHint != null ? identityHint : ref.identity();
        try {
            listener.isRegistered(identity, ref.runId(), lease.owner(), lease.epoch());
        } catch (RuntimeException ex) {
            log.warn("resume notify register failed key={} owner={} epoch={} (continuing without notification)",
                    lease.key(), lease.owner(), lease.epoch(), ex);
        }
    }

    private void notifyResumeLost(String key, long epoch, String owner) {
        ResumeNotifyListener listener = this.resumeNotifyListener;
        if (listener == null || key == null) {
            return;
        }
        RunKeyScope.RunRef ref = RunStore.runRefFromLeaseKey(key);
        if (ref == null) {
            return;
        }
        try {
            listener.onLeaseLost(ref.identity(), ref.runId(), owner(owner), epoch);
        } catch (RuntimeException ex) {
            log.warn("resume notify lost event failed key={} owner={} epoch={}", key, owner, epoch, ex);
        }
    }

    private void notifyResumeUnavailable(String key, long epoch, String owner) {
        ResumeNotifyListener listener = this.resumeNotifyListener;
        if (listener == null || key == null) {
            return;
        }
        RunKeyScope.RunRef ref = RunStore.runRefFromLeaseKey(key);
        if (ref == null) {
            return;
        }
        try {
            listener.onLeaseUnavailable(ref.identity(), ref.runId(), owner(owner), epoch);
        } catch (RuntimeException ex) {
            log.warn("resume notify unavailable event failed key={} owner={} epoch={}", key, owner, epoch, ex);
        }
    }

    private void notifyResumeReleased(Lease lease) {
        ResumeNotifyListener listener = this.resumeNotifyListener;
        if (listener == null || lease == null || lease.key() == null) {
            return;
        }
        RunKeyScope.RunRef ref = RunStore.runRefFromLeaseKey(lease.key());
        if (ref == null) {
            return;
        }
        try {
            listener.onLeaseReleased(ref.identity(), ref.runId(), lease.owner(), lease.epoch());
        } catch (RuntimeException ex) {
            log.warn("resume notify release event failed key={} owner={} epoch={}", lease.key(), lease.owner(),
                    lease.epoch(), ex);
        }
    }

    public void notifyRunDeleted(TenantUser identity, String runId) {
        ResumeNotifyListener listener = this.resumeNotifyListener;
        if (listener == null || identity == null || StringUtils.isBlank(runId)) {
            return;
        }
        try {
            listener.onRunDeleted(identity, runId);
        } catch (RuntimeException ex) {
            log.warn("resume notify delete event failed runId={}", runId, ex);
        }
    }

    private void notifyResumeIfAcquired(AcquireResult result) {
        if (result != null && result.isAcquired() && result.lease() != null) {
            notifyResumeRegister(result.lease(), null);
        }
    }

    /**
     * 进程内所有权视图（{@code key + "\0" + owner} → 已到手的租约）。
     */
    private final Map<String, Lease> held = new ConcurrentHashMap<>();

    /**
     * 正在续租的租约任务（{@code key + "\0" + owner} → epoch + 关闭器）。
     *
     * <p>同一 {@code (key, owner)} 只能有一个任务；epoch 不同的新登记替换旧任务，
     * 迟到的旧 tick 只能按自己的 epoch 停止自己，不得停掉新任务。
     */
    private final Map<String, DrivingTask> driving = new ConcurrentHashMap<>();

    private final Object drivingLock = new Object();

    private record DrivingTask(long epoch, AutoCloseable handle) {
    }

    private static final int MAX_DRIVING_TASKS = 1024;

    /**
     * {@link #ended} 的固定容量上限（经审查的固定值）。
     *
     * <p>墓碑只为本进程参与过且丢租的 run 记账，量级远小于会话/轮次总数；4096 足以覆盖
     * 单实例 2C4G 规格下的长尾，同时给出确定的内存上界。满额后<b>不淘汰、不按时间清理</b>，
     * 而是置实例级 fail-closed 标志（见 {@link #endedOverflow}）。
     */
    private static final int MAX_ENDED_TOMBSTONES = 4096;

    /**
     * 已结束的租约状态（{@code key + "\0" + owner} → {@link LeaseAuthority#LOST} /
     * {@link LeaseAuthority#UNAVAILABLE}）。
     *
     * <p>为什么必须留"墓碑"：丢租/不可用时 {@link #held} 里的视图会被移除（或被保留等待恢复），
     * 若只看 {@code heldEpoch == 0} 就会把"持过但已丢"误判成"从未持租"，写权限随之放大。
     * 墓碑只由成功 {@code acquire}（同 owner 重新持有）或成功 {@code release}（自愿归还）清除。
     *
     * <p>只有带 hash tag / fence 的 run 租约会写入本表；无 tag 周期资源锁不参与写权限判定，
     * 不为唯一 owner 留墓碑，其释放异常视图在 {@link #isReleased(Lease)} 中确定性清理。</p>
     *
     * <h2>生命周期边界（如实登记）</h2>
     * <ul>
     * <li>run 墓碑清除通道只有两条：成功 acquire / 成功 release（见上）；进程退出由 {@code shutdown()} 清空；</li>
     * <li><b>没有</b> TTL 到期或 LRU 淘汰：任何"自动放行"都会把 LOST 重新变成可写（plain SET），
     * 正是 fencing 要消灭的形态；</li>
     * <li><b>固定容量</b>（{@link #MAX_ENDED_TOMBSTONES}）：满额后新墓碑被<b>拒绝登记</b>并置
     * 实例级 fail-closed 标志 {@link #endedOverflow}。此后所有既无墓碑也无持有视图的键
     * {@link #authority} 一律返回 {@link LeaseAuthority#UNAVAILABLE}（只读），
     * 直到进程退出 —— 不会把任何 LOST 重新变成可写；结构化 ERROR 日志与
     * {@link #isEndedTombstoneOverflowed()} / {@link #endedTombstones()} 提供可观测面；</li>
     * <li>{@link com.example.configmgr.ai.run.RunStore#deleteRun} <b>不</b>清墓碑：它只释放"仍持有"
     * 的租约（{@code releaseIfHeld}）；丢租的 run 已无视图可放。删键之后仍可能有陈旧写者
     * （旧驱动线程）尝试 plain 写，清墓碑等于给它重新开门。当前生产代码没有会话销毁路径调用
     * {@code deleteRun}（仅测试/运维清理），故这里选择<b>保留墓碑</b>而不是为省内存牺牲 fencing。</li>
     * </ul>
     */
    private final Map<String, LeaseAuthority> ended = new ConcurrentHashMap<>();

    /**
     * {@link #ended} 的插入锁。
     *
     * <p>只在冷路径（登记/拒绝墓碑）使用，保证容量是硬上界。
     */
    private final Object endedLock = new Object();

    /**
     * 墓碑容量耗尽的实例级 fail-closed 标志（只置不清，进程退出才随 {@code shutdown()} 重置）。
     *
     * <p>为什么必须实例级：被拒绝登记的键没有自己的墓碑，若只丢掉那一条，{@link #authority}
     * 会把它读成"从未持租 ⇒ 可写"——正是 fencing 要消灭的形态。标志置上后，无墓碑/无视图的键
     * 一律只读；已持有（HELD）与既有 LOST/UNAVAILABLE 墓碑不受影响，fence 语义不削弱。
     */
    private volatile boolean endedOverflow;

    /**
     * 租约设施的最近观测健康度（{@link #authority} 的"从未持租"分支用）。
     *
     * <p>任何一次<b>设施级</b> Redis 异常都会把它置 false；任何一次成功命令置 true。false 时
     * {@link #isFacilityHealthy()} 会做一次有节流的 {@code PING} 自证 —— 正常路径零额外往返。
     *
     * <p><b>本线程被取消/中断</b>引起的失败<b>不</b>动这位：那是线程局部信号，不是"设施坏了"
     * （见 {@link #isLocalThreadInterrupt(Throwable)}）。把它记到共享位上，一个被取消的轮次就能
     * 让同实例别的正常轮次在本拍被判成只读。
     */
    private volatile boolean facilityHealthy = true;

    /**
     * 上次 {@code PING} 自证的时刻（毫秒；{@link #isFacilityHealthy()} 的节流锚点）。
     */
    private final java.util.concurrent.atomic.AtomicLong lastHealthProbeMs = new java.util.concurrent.atomic.AtomicLong();

    /**
     * 上次 {@code PING} 自证的结论（节流窗口内复用）。
     *
     * <p><b>初值 false = "还没有结论"</b>：{@code facilityHealthy} 为假说明设施刚被观测到失败，
     * 此时"尚未探出结论"不能当"健康"。初值为 true 时，一次在飞探针期间的并发判定会拿到它，
     * 把"设施已知不可用"读成"从未持租 ⇒ 可写"。
     */
    private volatile boolean lastProbeOk;

    /**
     * 设施健康自证的最小间隔（毫秒）：避免断连时每帧/每笔写都等一次 PING 超时。
     */
    private static final long HEALTH_PROBE_INTERVAL_MS = 1000L;

    @Autowired
    public LeaseService(StringRedisTemplate redis, AiProperties properties) {
        this(redis, properties, new DefaultRenewScheduler(), InstanceId.get());
    }

    /**
     * 测试/局部装配用（可注入续租调度缝与实例标识）。
     *
     * <p>生产装配走 {@link #LeaseService(StringRedisTemplate, AiProperties)}（{@code @Autowired}）。
     * 本构造器对包外开放，是为了让跨包用例（{@code gate/ConfirmGateLeaseTest}）能用真实语义
     * （真 epoch、真脚本比对）验证确认门侧的接线，而不是拿 mock 自证。
     */
    public LeaseService(StringRedisTemplate redis, AiProperties properties, RenewScheduler scheduler,
                        String instanceId) {
        this.redis = redis;
        this.properties = properties;
        this.scheduler = scheduler;
        this.instanceId = instanceId;
        this.ownExecutor = scheduler instanceof DefaultRenewScheduler defaultScheduler ? defaultScheduler.executor : null;
    }

    /**
     * 本实例标识（与 {@link RunStore#instanceId()} 同源）。
     */
    public String instanceId() {
        return this.instanceId;
    }

    // ── 抢 / 续 / 放 ────────────────────────────────────────────────────────

    /**
     * 抢一份租约（只问"拿到没有"的薄包装，语义与三态见 {@link #acquire(String, Duration)}）。
     *
     * <p>调用方若需要区分"别人持有"与"设施不可用"，用 {@code acquire(...)} —— 把后者当"别人持有"
     * 会让一次 Redis 抖动变成"全线拒绝续跑"。
     *
     * @return 拿到（新抢或可重入）返回租约；被占用 / Redis 不可用返回 empty
     */
    public Optional<Lease> tryAcquire(String key, Duration ttl) {
        return Optional.ofNullable(acquire(key, ttl).lease());
    }

    /**
     * 带 owner 的 {@link #tryAcquire(String, Duration)}（L1 资源互斥：同一实例内的不同持有者互斥）。
     */
    public Optional<Lease> tryAcquire(String key, Duration ttl, String owner) {
        return Optional.ofNullable(acquire(key, ttl, owner).lease());
    }

    /**
     * 抢一份租约（<b>三态</b>：拿到 / 别人持有 / 设施不可用，见 {@link AcquireOutcome}）。
     *
     * <p>可重入走<b>进程内视图短路</b>（不复查 Redis TTL）：TTL 到期被别人接管的那一侧，
     * 由"fencing 写被拒"（{@code RunStore#save} 的 STALE_EPOCH）与"续租失败即放弃视图"
     * （{@link #markDriving}）兜底 —— 短路的代价至多是一个续租间隔（10s），换来的是热路径零往返。
     *
     * <p>只接受<b>无 tag 的资源锁键</b>（{@code ai:lock:*} / {@code ai:purge:*} 等）。
     * 带 hash tag 的键属于 run 租约，必须走 {@link #acquireFenced(String, String, Duration)}；
     * 无 fence 会被显式拒绝（编程错误），不会静默降级成全局资源锁。
     */
    public AcquireResult acquire(String key, Duration ttl) {
        return acquire(key, ttl, this.instanceId);
    }

    /**
     * 抢一份租约，持有者由调用方指定（{@code owner} 缺省 = 本实例标识）。
     *
     * <p>语义与 epoch / created 判据与 {@link #acquire(String, Duration)} 完全一致，区别只在
     * "谁"：进程内视图按 {@code key + "\0" + owner} 记账，脚本返回的现值也按 {@code owner} 比对 ——
     * 同一 Redis 键上 owner 不同即"别人持有"（{@link AcquireOutcome#HELD_ELSEWHERE}），
     * 只有 owner 相同才算重入（{@code created=false}，没有释放权）。
     */
    public AcquireResult acquire(String key, Duration ttl, String owner) {
        return acquire(key, null, ttl, owner);
    }

    /**
     * 带 fence 的 {@link #acquireFenced(String, String, Duration, String)}（owner 缺省 = 本实例标识）。
     */
    public AcquireResult acquireFenced(String key, String fenceKey, Duration ttl) {
        return acquireFenced(key, fenceKey, ttl, this.instanceId);
    }

    /**
     * 抢租，<b>带上该租约的 fence 键</b>（run 租约的唯一生产入口）：三键同槽原子自愈。
     *
     * <p>fence 键必须与租约键<b>同槽</b>：RunStore 租约显式比较 tenant/user/runId，其它带 tag 租约比较同一
     * {@code {<tenantId>:<userId>}} tag，否则脚本本身就是 CROSSSLOT 或误用其它 run 的计数器/围栏。
     * <b>fence 必填</b>：run 租约没有"无 fence"形态；资源锁（无 fence）走
     * {@link #acquire(String, Duration, String)} 的全局 token 口径。
     */
    public AcquireResult acquireFenced(String key, String fenceKey, Duration ttl, String owner) {
        if (StringUtils.isBlank(fenceKey)) {
            throw new IllegalArgumentException("Run lease requires a fence: key=" + key);
        }
        return acquire(key, fenceKey, ttl, owner);
    }

    /**
     * 带 fence 的薄包装（owner 缺省 = 本实例标识；语义同 {@link #acquireFenced}）。
     */
    public Optional<Lease> tryAcquireFenced(String key, String fenceKey, Duration ttl) {
        return tryAcquireFenced(key, fenceKey, ttl, this.instanceId);
    }

    /**
     * 带 fence 的薄包装（语义同 {@link #acquireFenced}，只问"拿到没有"）。
     */
    public Optional<Lease> tryAcquireFenced(String key, String fenceKey, Duration ttl, String owner) {
        return Optional.ofNullable(acquireFenced(key, fenceKey, ttl, owner).lease());
    }

    private AcquireResult acquire(String key, String fenceKey, Duration ttl, String owner) {
        String leaseTag = hashTagOf(key);
        if (fenceKey == null) {
            // 编程错误（不是运行时降级面）：带 tag 的键是 run 租约，必须带同槽 fence。
            // 静默改走全局资源锁会让 epoch 与 run 的 fence 脱钩 —— 在 try 之外直接抛。
            if (leaseTag != null) {
                throw new IllegalArgumentException("A lease with a hash tag requires a fence (run leases have no fence-free form): key="
                        + key + " tag=" + leaseTag);
            }
        } else {
            // 入口闸：RunStore 租约按新键形显式比较 tenant/user/runId；其它带 tag 租约仍按同 tag 校验。
            // 传错 run 的 fence 会让三键脚本误用其它 run 的计数/围栏 —— 这是编程错误，在 try 之外直接抛。
            RunKeyScope.RunRef leaseRef = RunStore.runRefFromLeaseKey(key);
            if (leaseRef != null) {
                RunKeyScope.RunRef fenceRef = RunKeyScope.parseTenantUserScopedKey(RunStore.FENCE_RUN_PREFIX, fenceKey);
                if (ObjectUtils.notEqual(leaseRef, fenceRef)) {
                    throw new IllegalArgumentException("fenceKey must share the lease run slot (同槽同 tenant/user/runId): key="
                            + key + ", fence=" + fenceKey);
                }
            } else {
                String fenceTag = hashTagOf(fenceKey);
                if (leaseTag == null || ObjectUtils.notEqual(leaseTag, fenceTag)) {
                    throw new IllegalArgumentException("fenceKey must share the lease key slot (same hash tag): key=" + key
                            + " tag=" + leaseTag + ", fence=" + fenceKey + " tag=" + fenceTag);
                }
            }
        }
        String holder = owner(owner);
        Duration effective = effectiveLeaseTtl(ttl);
        String viewKey = viewKey(key, holder);
        Lease already = this.held.get(viewKey);
        if (already != null) {
            // 可重入短路：同 owner 重复 acquire 不得再 SET（L3），也不消耗新 epoch。
            // created=false：租约不是这次调用创建的 ⇒ 本次调用没有释放权。
            notifyResumeRegister(already, null);
            return new AcquireResult(AcquireOutcome.ACQUIRED, already, false);
        }
        try {
            if (fenceKey == null) {
                // 无 fence（资源锁）：取号走全局计数器（仅 token 用，不参与 fencing），两步式。
                AcquireResult result = acquireWithoutFence(key, holder, viewKey, effective);
                notifyResumeIfAcquired(result);
                return result;
            }
            // 带 fence：三键同槽原子自愈。入口闸已保证 RunStore 租约与 fence 同 run、其它带 tag 租约同 tag。
            String epochKey = epochKeyFor(key);
            if (epochKey == null) {
                throw new IllegalArgumentException("Run lease requires a RunStore lease key shape with tenant/user/runId: key="
                        + key);
            }
            String raw = this.redis.execute(ACQUIRE_SCRIPT, List.of(key, epochKey, fenceKey), holder,
                    String.valueOf(effective.toMillis()), String.valueOf(epochTtlMillis()));
            AcquireResult result = interpret(key, holder, viewKey, raw);
            notifyResumeIfAcquired(result);
            return result;
        } catch (Exception ex) {
            if (isLocalThreadInterrupt(ex)) {
                // 本线程被取消/中断（取消一轮会 dispose 上游，boundedElastic 工具线程真的会被 interrupt）：
                // 这一任"还在不在"确实不可知 ⇒ 本轮只读（不得继续本次写）。但不能把这个<b>线程局部</b>信号
                // 记成整个实例的设施故障：那会让同实例另一个正常轮次在 1s 节流窗口里被连坐判成
                // UNAVAILABLE，终态/终帧被写门跳过。
                //
                // 墓碑只给 run 租约（有 fence）：写门（RunStore#isWritePermitted）读 authority 的正是这条路径。
                // 资源锁（fenceKey == null）的调用方不读 authority，失败的 acquire 也没有 release/verify
                // 去清墓碑 —— 在这里落墓碑等于往无 TTL 的 ended 里留一条永久垃圾；资源锁的失败语义
                // 本来由调用方按"没拿到锁"降级（同一个 UNAVAILABLE 结论）。
                if (fenceKey != null) {
                    markEnded(viewKey, LeaseAuthority.UNAVAILABLE);
                }
                log.warn("lease acquire interrupted on this thread key={} owner={} (local cancellation, not facility fault; read-only this turn)",
                        key, holder, ex);
                return new AcquireResult(AcquireOutcome.UNAVAILABLE, null);
            }
            markFacilityUnhealthy(ex);
            log.warn("lease acquire degraded key={} owner={} (Redis unavailable; consumer must fail closed)", key, holder, ex);
            return new AcquireResult(AcquireOutcome.UNAVAILABLE, null);
        }
    }

    /**
     * 无 tag 的资源锁：脚本外取号 + 单键 GET/SET（其 epoch 不参与 fencing，乱序无害）。
     */
    private AcquireResult acquireWithoutFence(String key, String holder, String viewKey, Duration effective) {
        String current = this.redis.opsForValue().get(key);
        this.facilityHealthy = true;
        if (current != null) {
            Lease present = parse(key, current);
            if (present == null) {
                log.warn("lease current value malformed key={} value={} (treating as held; not stealing another owner's lease)", key, current);
                return new AcquireResult(AcquireOutcome.HELD_ELSEWHERE, null);
            }
            if (ObjectUtils.notEqual(holder, present.owner())) {
                return new AcquireResult(AcquireOutcome.HELD_ELSEWHERE, null);
            }
            // 视图丢失但 Redis 里仍是自己那一任：重入，created=false（没有释放权）
            this.held.put(viewKey, present);
            this.ended.remove(viewKey);
            return new AcquireResult(AcquireOutcome.ACQUIRED, present, false);
        }
        long epoch = nextEpoch();
        String raw = this.redis.execute(ACQUIRE_UNTAGGED_SCRIPT, List.of(key), epoch + "|" + holder,
                String.valueOf(effective.toMillis()));
        return interpret(key, holder, viewKey, raw);
    }

    /**
     * 把抢租脚本的返回值翻译成三态结论（两条脚本共用）。
     *
     * <p>脚本返回 {@code <epoch>|<owner>|<created>}：owner 不是自己 ⇒ 别人持有（败方那个号作废，
     * 只增不减，跳号无害）；是自己且 {@code |1} ⇒ 本次创建（有释放权）；{@code |0} ⇒ 命中现值
     * （同主重入/视图丢失，<b>没有</b>释放权）。
     */
    private AcquireResult interpret(String key, String holder, String viewKey, String raw) {
        Lease current = parse(key, raw);
        if (current == null) {
            log.warn("lease script returned empty key={} owner={} (treating as held; not stealing another owner's lease)", key, holder);
            return new AcquireResult(AcquireOutcome.HELD_ELSEWHERE, null);
        }
        if (ObjectUtils.notEqual(holder, current.owner())) {
            return new AcquireResult(AcquireOutcome.HELD_ELSEWHERE, null);
        }
        this.held.put(viewKey, current);
        this.ended.remove(viewKey);
        this.facilityHealthy = true;
        return new AcquireResult(AcquireOutcome.ACQUIRED, current, isCreatedFlag(raw));
    }

    /**
     * 校验"本实例是否<b>仍然</b>持有该 epoch"：一次往返，比对在 Lua 内完成。
     *
     * <p>与 {@link #heldEpoch(String)} 的分工：{@code heldEpoch} 是<b>进程内视图</b>（零往返，但可能在
     * "租约已过期被接管、续租还没失败"的窗口里说谎）；本方法是<b>对着 Redis 的真值校验</b>，
     * 用在"入口处决定要不要驱动这一轮"这种一次性的判定上（续跑准入），不放在热路径。
     *
     * <p>校验失败即作废进程内视图（别再拿它当 fencing 依据）；设施不可用返回
     * {@link Hold#UNAVAILABLE}，消费者必须在写/危险操作前失败关闭。
     */
    public Hold verifyHeld(String key, long epoch) {
        return verifyHeld(key, epoch, this.instanceId);
    }

    /**
     * 带 owner 的归属校验（与 {@link #acquire(String, Duration, String)} 同一 owner 口径）。
     */
    public Hold verifyHeld(String key, long epoch, String owner) {
        if (key == null || epoch <= 0L) {
            return Hold.LOST;
        }
        String holder = owner(owner);
        String viewKey = viewKey(key, holder);
        try {
            Long held = this.redis.execute(VERIFY_SCRIPT, List.of(key), epoch + "|" + holder);
            this.facilityHealthy = true;
            if (held != null && held > 0L) {
                this.ended.remove(viewKey);
                return Hold.HELD;
            }
            // 只有带 fence 的 run 租约需要墓碑；周期资源锁的唯一 owner 不进无界 ended 表。
            if (hashTagOf(key) != null) {
                markEnded(viewKey, LeaseAuthority.LOST);
            }
            // 现值已不是自己那一任：只摘<b>匹配的那一任</b>（R3）—— 若视图已经换成更新的 epoch，
            // 这次校验说明的是"被校验的那一任没了"，不能顺手把当前那一任也作废。
            Lease local = this.held.get(viewKey);
            if (local != null && local.epoch() == epoch) {
                this.held.remove(viewKey, local);
            }
            notifyResumeLost(key, epoch, holder);
            return Hold.LOST;
        } catch (Exception ex) {
            // 局部中断只让"这一任"降级（run 墓碑钉住只读），不动设施健康位。
            markFacilityUnhealthy(ex);
            if (hashTagOf(key) != null) {
                markEnded(viewKey, LeaseAuthority.UNAVAILABLE);
            }
            notifyResumeUnavailable(key, epoch, holder);
            log.warn("lease ownership check degraded key={} owner={} epoch={} (Redis unavailable; read-only, no progress)", key, holder,
                    epoch, ex);
            return Hold.UNAVAILABLE;
        }
    }

    /**
     * 续租：只有现值仍是自己那一任（epoch + owner）才续。
     *
     * <p>本重载只回答 true/false。需要区分"确定丢租"与"设施不可用"的调用方用
     * {@link #renewState} —— 两者在布尔面上都是 false，但可写性/恢复路径不同。
     */
    public boolean isRenewed(Lease lease, Duration ttl) {
        return renewState(lease, ttl) == RenewOutcome.RENEWED;
    }

    /**
     * 续租并给出<b>三态</b>（续租 fencing 收口批）。
     *
     * <ul>
     * <li>Lua 返回 1 ⇒ {@link RenewOutcome#RENEWED}；清掉墓碑（设施此刻确实是自己的）；</li>
     * <li>Lua 返回 0 ⇒ {@link RenewOutcome#LOST}：<b>确定</b>丢租，留下 LOST 墓碑 ⇒ 写权限只读；</li>
     * <li>异常 ⇒ {@link RenewOutcome#UNAVAILABLE}：不知道还在不在，留 UNAVAILABLE 墓碑 ⇒
     *     只读不推进；下一拍续上即恢复 HELD（不是永久毒化）。</li>
     * </ul>
     *
     * <p>返回值不抛异常：续租是后台/等待循环动作，单拍失败由调用方决定重试节奏。
     */
    public RenewOutcome renewState(Lease lease, Duration ttl) {
        if (lease == null) {
            return RenewOutcome.UNAVAILABLE;
        }
        Duration effective = effectiveLeaseTtl(ttl);
        String viewKey = viewKey(lease.key(), lease.owner());
        try {
            Long renewed = this.redis.execute(RENEW_SCRIPT, List.of(lease.key()), lease.token(),
                    String.valueOf(effective.toMillis()));
            this.facilityHealthy = true;
            if (renewed != null && renewed > 0L) {
                this.ended.remove(viewKey);
                return RenewOutcome.RENEWED;
            }
            if (hashTagOf(lease.key()) != null) {
                markEnded(viewKey, LeaseAuthority.LOST);
            }
            notifyResumeLost(lease.key(), lease.epoch(), lease.owner());
            return RenewOutcome.LOST;
        } catch (Exception ex) {
            // 局部中断只影响这一拍（run 的 UNAVAILABLE 墓碑钉住只读），不动设施健康位。
            markFacilityUnhealthy(ex);
            if (hashTagOf(lease.key()) != null) {
                markEnded(viewKey, LeaseAuthority.UNAVAILABLE);
            }
            notifyResumeUnavailable(lease.key(), lease.epoch(), lease.owner());
            if (LogRateLimits.shouldLog(log, org.slf4j.event.Level.WARN, "lease-renew")) {
                log.warn("lease renew failed key={} epoch={} further occurrences may be suppressed", lease.key(), lease.epoch(), ex);
            }
            return RenewOutcome.UNAVAILABLE;
        }
    }

    /**
     * 释放：句柄必须有创建权，且现值仍是自己那一任才删（错 epoch / 错 owner 不删别人的租约）。
     */
    public boolean isReleased(Lease lease) {
        if (lease == null || !lease.created()) {
            return false;
        }
        try {
            Long released = this.redis.execute(RELEASE_SCRIPT, List.of(lease.key()), lease.token());
            this.facilityHealthy = true;
            // R3：<b>条件删除</b> —— 只有"本进程的视图仍是这一任"才摘视图、才停续租任务。
            // 入口就无条件 stopDriving、失败分支无条件 held.remove(key) 时：一个迟到的
            // release(旧租约) 会把本进程<b>当前</b>那一任的视图与续租任务一起误杀（新主人于是
            // 拿不回 fencing 依据、续租也停了）。"错 epoch 不删别人的键"由脚本保证，
            // "错 epoch 不动别人的进程内状态"由这里的条件删除保证。
            // 视图与续租任务按 (key, owner) 记账 —— 错 owner 的 release 也摘不到别人那一任。
            String viewKey = viewKey(lease.key(), lease.owner());
            if (this.held.remove(viewKey, lease)) {
                stopDrivingExact(viewKey);
            }
            if (released != null && released > 0L) {
                // 自愿归还：这一任已经结束，墓碑一并清掉（之后若还有迟到写，那是调用方 bug，
                // 由 RunStore 的"终态之后不再写"契约兜底；保留墓碑会让正常的下一任被误判只读）。
                this.ended.remove(viewKey);
                notifyResumeReleased(lease);
            } else if (hashTagOf(lease.key()) != null) {
                markEnded(viewKey, released == null ? LeaseAuthority.UNAVAILABLE : LeaseAuthority.LOST);
                if (released == null) {
                    notifyResumeUnavailable(lease.key(), lease.epoch(), lease.owner());
                } else {
                    notifyResumeLost(lease.key(), lease.epoch(), lease.owner());
                }
            }
            return released != null && released > 0L;
        } catch (Exception ex) {
            // run 租约保留进程内视图与 fencing 墓碑；资源锁不参与 authority，失败后立即忘掉这一任，
            // 周期任务的唯一 owner 因此不会随扫描次数在 held/ended 中累积。Redis 键仍由原 TTL 收敛。
            markFacilityUnhealthy(ex);
            String viewKey = viewKey(lease.key(), lease.owner());
            if (hashTagOf(lease.key()) == null) {
                if (this.held.remove(viewKey, lease)) {
                    stopDrivingExact(viewKey);
                }
                this.ended.remove(viewKey);
            } else {
                markEnded(viewKey, LeaseAuthority.UNAVAILABLE);
            }
            notifyResumeUnavailable(lease.key(), lease.epoch(), lease.owner());
            log.warn("lease release failed key={} epoch={}", lease.key(), lease.epoch(), ex);
            return false;
        }
    }

    /**
     * 释放"本进程持有的"租约（未持有返回 false，不触 Redis）。
     */
    public boolean isReleasedIfHeld(String key) {
        return isReleasedIfHeld(key, this.instanceId);
    }

    /**
     * 带 owner 的 {@link #isReleasedIfHeld(String)}（只放这个 owner 那一任）。
     */
    public boolean isReleasedIfHeld(String key, String owner) {
        Lease lease = key == null ? null : this.held.get(viewKey(key, owner(owner)));
        return lease != null && isReleased(lease);
    }

    /**
     * 进程内所有权视图（0 = 未持有）。fencing 写与 {@code ai:claim:} 值都读它。
     */
    public long heldEpoch(String key) {
        return heldEpoch(key, this.instanceId);
    }

    /**
     * 带 owner 的进程内所有权视图（同一键上不同 owner 各自独立）。
     */
    public long heldEpoch(String key, String owner) {
        Lease lease = key == null ? null : this.held.get(viewKey(key, owner(owner)));
        return lease == null ? 0L : lease.epoch();
    }

    /**
     * 进程内持有的租约（未持有返回 empty）。
     */
    public Optional<Lease> heldLease(String key) {
        return heldLease(key, this.instanceId);
    }

    /**
     * 带 owner 的 {@link #heldLease(String)}。
     */
    public Optional<Lease> heldLease(String key, String owner) {
        return Optional.ofNullable(key == null ? null : this.held.get(viewKey(key, owner(owner))));
    }

    /**
     * 读取键上当前租约（对着 Redis 真值，不走进程内视图；不存在返回 empty；设施故障上抛）。
     */
    public Optional<Lease> currentLease(String key) {
        if (key == null) {
            return Optional.empty();
        }
        String raw = this.redis.opsForValue().get(key);
        this.facilityHealthy = true;
        if (raw == null) {
            return Optional.empty();
        }
        Lease current = parse(key, raw);
        if (current == null) {
            log.warn("lease current value malformed key={} (treating as held elsewhere)", key);
        }
        return Optional.ofNullable(current);
    }

    // ── 写权限的权威判定（续租 fencing 收口批） ─────────────────────────────

    /**
     * 本实例在 {@code key} 上的写权限（owner 缺省 = 本实例标识）。
     */
    public LeaseAuthority authority(String key) {
        return authority(key, this.instanceId);
    }

    /**
     * <b>写权限的权威判定</b>：{@link LeaseAuthority} 四态（判据见枚举注）。
     *
     * <p>顺序刻意是<b>墓碑 → 视图 → 从未持租</b>：
     * <ol>
     * <li>LOST 是终局（别人已接管，重新持租前一律只读）；</li>
     * <li>UNAVAILABLE 优先于"视图还在"：续租异常时视图刻意保留（下一拍续上即可复工），
     *     但那一拍不能写；</li>
     * <li>视图在 ⇒ HELD；</li>
     * <li>没有墓碑也没有视图 ⇒ 从未持租：仅当设施能自证正常时放行普通写
     *     （{@link #isFacilityHealthy()}）。</li>
     * </ol>
     *
     * <p>本方法<b>不抛异常</b>：它被热路径（每帧/每笔写）调用，判定必须总能给出结论。
     */
    public LeaseAuthority authority(String key, String owner) {
        if (key == null) {
            return LeaseAuthority.NEVER_HELD;
        }
        String viewKey = viewKey(key, owner(owner));
        LeaseAuthority endedState = this.ended.get(viewKey);
        if (endedState == LeaseAuthority.LOST) {
            return LeaseAuthority.LOST;
        }
        if (endedState == LeaseAuthority.UNAVAILABLE) {
            return LeaseAuthority.UNAVAILABLE;
        }
        if (this.held.containsKey(viewKey)) {
            return LeaseAuthority.HELD;
        }
        if (this.endedOverflow) {
            // 墓碑容量已耗尽：无法证明这个键"从未持租"，实例级 fail-closed，绝不放行 plain 写。
            return LeaseAuthority.UNAVAILABLE;
        }
        return isFacilityHealthy() ? LeaseAuthority.NEVER_HELD : LeaseAuthority.UNAVAILABLE;
    }

    /**
     * 当前墓碑条数。
     *
     * <p>只读观测面：不触发任何 Redis 命令。
     *
     * @return 已登记的已结束租约墓碑数量
     */
    public int endedTombstones() {
        return this.ended.size();
    }

    /**
     * 墓碑容量是否已耗尽、实例是否处于 fail-closed。
     *
     * <p>只读观测面，语义见 {@link #endedOverflow}。
     *
     * @return {@code true} = 容量已耗尽，无墓碑/无视图的键一律只读
     */
    public boolean isEndedTombstoneOverflowed() {
        return this.endedOverflow;
    }

    /**
     * 设施是否"能自证正常"（{@link #authority} 的从未持租分支）。
     *
     * <p>正常路径零额外往返（上一次成功命令已把 {@code facilityHealthy} 置真）。只有观测到失败后
     * 才做一次有节流的 {@code PING}：断连时每帧都等 PING 超时会把流式路径拖垮。
     * {@code PING} 成功即恢复"正常"——Redis 恢复后不需要重启进程。
     *
     * <p><b>节流窗口内复用的结论永远不会比最后一次观测更乐观</b>：任何一次<b>设施级</b>失败都会把
     * {@code lastProbeOk} 一起作废（{@link #markFacilityUnhealthy(Throwable)}），所以这里不可能返回一个
     * "设施其实刚刚已经坏了"的 {@code true}。探针在飞时（抢不到节流令牌 / 未出结论）同样返回
     * 缓存值 —— 此时缓存已被失败观测置假，结果是"状态不可知 ⇒ 只读"，不会放大成可写。
     *
     * <p><b>唯一的例外</b>：探针被<b>本线程的中断</b>打断（{@link #getFacilityProbe()} 返回 {@code null}）。
     * 那不是设施结论，既不写 {@code lastProbeOk} 也不留在节流窗口里 —— 只放掉节流令牌让下一个
     * 调用方（通常是别的线程）立刻重探，本次仍回答"不可知 ⇒ 只读"。否则一个被取消的线程就能
     * 替整个实例宣布"设施坏了"。
     */
    private boolean isFacilityHealthy() {
        if (this.facilityHealthy) {
            return true;
        }
        long now = System.currentTimeMillis();
        long last = this.lastHealthProbeMs.get();
        if (now - last < HEALTH_PROBE_INTERVAL_MS) {
            return this.lastProbeOk;
        }
        if (!this.lastHealthProbeMs.compareAndSet(last, now)) {
            return this.lastProbeOk;
        }
        Boolean ok = getFacilityProbe();
        if (ok == null) {
            // 探针被本线程中断打断：不是设施结论。放掉节流令牌（下一个调用方立刻重探），
            // 本次按"状态不可知 ⇒ 只读"回答。
            this.lastHealthProbeMs.compareAndSet(now, 0L);
            return false;
        }
        this.lastProbeOk = ok;
        if (ok) {
            this.facilityHealthy = true;
            log.info("lease facility self-check recovered (PING ok): write authority back to never-held, normal writes");
        }
        return ok;
    }

    /**
     * 观测到设施失败：<b>同时</b>作废"设施正常"与"上一拍探针结论"两份记忆。
     *
     * <p>只清前者不够：探针结论有 1s 节流，若仍留下上一次的 {@code true}，节流窗口内的
     * {@link #authority} 会把"设施刚刚已经坏了"读成 {@code NEVER_HELD}（可写）。
     *
     * <p><b>窄分类</b>：{@code facilityHealthy} 是整个 {@code LeaseService} 实例共享的位，只有
     * <b>设施级</b>失败才配动它。{@link #isLocalThreadInterrupt(Throwable)} 为真时这次失败只是
     * 本线程被取消/中断（Redis 本身没事），降级范围收敛到"本次调用 / 这一任"，不动共享位。
     */
    private void markFacilityUnhealthy(Throwable cause) {
        if (isLocalThreadInterrupt(cause)) {
            if (LogRateLimits.shouldLog(log, org.slf4j.event.Level.WARN, "lease-local-interrupt-health")) {
                log.warn("facility health flag unchanged: failure caused by thread interrupt (local signal, not facility fault) further occurrences may be suppressed", cause);
            }
            return;
        }
        this.facilityHealthy = false;
        this.lastProbeOk = false;
    }

    /**
     * 这条异常是否只是<b>本线程被取消/中断</b>的局部后果（不是设施故障）。
     *
     * <p>判据是<b>因果链里有 {@link InterruptedException}</b>。这条链按 Lettuce / Spring 的包装形态
     * 推断，并由用例逐层复刻（{@code LeaseLocalInterruptHealthTest}）：
     * {@code org.springframework.data.redis.RedisSystemException("Redis command interrupted")} ←
     * {@code io.lettuce.core.RedisCommandInterruptedException} ← {@code java.lang.InterruptedException}
     * （{@code LettuceExceptionConverter} 折外层时<b>保留 cause</b>）。
     *
     * <p><b>证据口径（勿过度引用）</b>：CI 日志里<b>租约降级那一行只有顶层 message</b>
     * （{@code RedisSystemException: Redis command interrupted}），<b>没有</b>逐层 cause；内层两级
     * 是按上述包装形态推断 + 用例复刻的，不是"从 CI 日志逐层核对到"的。同一次 CI 里其它 Redis 命令
     * （如 {@code SessionPurgeGuard} 的 {@code hasKey}）的堆栈才打印了完整链 —— 那是另一条命令，
     * 只能佐证包装形态，不能当作本行的日志事实。
     *
     * <p><b>为什么不能用"catch 现场 interrupt 位还在"</b>：Lettuce 的同步等待就是
     * {@code CompletableFuture.get()}，中断时它<b>先清掉中断位</b>再抛 {@code InterruptedException}
     * （{@code Thread.interrupted()}）⇒ catch 现场 {@code isInterrupted()} 通常是假，按它判会得到一个
     * 永远不触发的死条件。因果链才是可靠证据。
     *
     * <p><b>为什么不会误吞真故障</b>：{@code RedisConnectionFailureException}、
     * {@code QueryTimeoutException}、CROSSSLOT 等设施级失败的链上没有 {@code InterruptedException}，
     * 仍走原有的 fail-closed 分支（{@link #markFacilityUnhealthy(Throwable)} 照旧作废共享健康位）。
     */
    static boolean isLocalThreadInterrupt(Throwable ex) {
        for (Throwable t = ex; t != null && t != t.getCause(); t = t.getCause()) {
            if (t instanceof InterruptedException) {
                return true;
            }
        }
        return false;
    }

    /**
     * 记一次"这一任已结束"的墓碑；LOST 是终局，不会被随后的 UNAVAILABLE 覆盖。
     *
     * <p>容量满额时<b>拒绝登记</b>并置实例级 fail-closed（{@link #endedOverflow}）：
     * 不淘汰既有墓碑、不按时间清理，因此任何 LOST 都不会被"自动放行"成可写。
     */
    private void markEnded(String viewKey, LeaseAuthority state) {
        if (viewKey == null || state == null) {
            return;
        }
        synchronized (this.endedLock) {
            LeaseAuthority existing = this.ended.get(viewKey);
            if (existing != null) {
                this.ended.put(viewKey, existing == LeaseAuthority.LOST ? LeaseAuthority.LOST : state);
                return;
            }
            if (this.ended.size() >= MAX_ENDED_TOMBSTONES) {
                if (!this.endedOverflow) {
                    this.endedOverflow = true;
                    log.error("lease ended tombstone capacity exhausted (max={}, current={}); instance fail-closed: authority() returns UNAVAILABLE for keys without tombstone or held view (no TTL/LRU eviction, LOST never becomes writable)",
                            MAX_ENDED_TOMBSTONES, this.ended.size());
                }
                return;
            }
            this.ended.put(viewKey, state);
        }
    }

    // ── 续租调度 ────────────────────────────────────────────────────────────

    /**
     * 开始按 {@code renew-interval} 续租（登记键是 {@code (key, owner)}：同一个 key 上不同 owner
     * 各有一个任务，同一 owner 重复调用无副作用）。
     *
     * <p>登记失败（调度器已停机等）会<b>抛给调用方</b>：本方法不替调用方还租 —— 只有创建者
     * （{@code AcquireResult#created()}）才有释放权，创建者须在自己的 catch 里按所有权
     * {@link #isReleased(Lease)} 后再重抛，避免留下一段无人续租的租约。
     */
    public void markDriving(Lease lease) {
        markDriving(lease, ALWAYS_ALIVE);
    }

    /**
     * 开始续租，但每一拍先问一句"这一轮还需要我活着吗"（僵尸续租）。
     *
     * <p>为什么需要存活判据：续租任务是不看业务的定时器。驱动线程死掉/轮次已收尾却没走到
     * {@code RunStore.save}（终态释放）时，定时器会把租约<b>永远</b>续下去 —— 别的实例既接不了管，
     * 运维也看不出"这个租约其实已经没有主人"。判据为假 ⇒ 停续租 + 按 {@code <epoch>|<owner>}
     * 条件释放（owner scoped，不会删掉接手者的租约）。
     *
     * <p><b>身份随租约携带</b>：续租线程是自建的裸单线程（没有请求身份），而判据里的读（快照是否
     * 非终态、本进程是否仍登记驱动）全部按<b>身份定键</b>。若在续租线程上用"线程身份"执行判据，
     * 带身份的轮次第一拍就会读到 {@code null} ⇒ 判"驱动者已不在" ⇒ 提前还租、fence 不再推进
     * （另一实例可接管 ⇒ 双驱动）。因此登记时把<b>记录身份</b>一并交给续租任务，每拍在它的作用域里
     * 执行判据。这里不读线程身份（避免把提交线程的残留身份当成记录身份）。
     *
     * @param alive    由调用方给出的"仍有驱动者"判据（例如"快照非终态 且 本进程仍有该轮的驱动标记"）；
     *                 {@code null} 等价于恒真（兼容既有调用）
     * @param identity 该轮记录身份（{@code null} = 记录没有身份：判据按 legacy 口径执行）
     */
    public void markDriving(Lease lease, BooleanSupplier alive, TenantUser identity) {
        markDriving(lease, alive, identity, null);
    }

    /**
     * 开始续租，并<b>显式指定续租时使用的 TTL</b>（性能/可靠性专项：会话销毁重试的全局锁）。
     *
     * <p>为什么需要它：{@link #markDriving(Lease, BooleanSupplier, TenantUser)} 用
     * {@code app.ai.lease.ttl}（默认 30s）续期。有的调用方<b>抢锁时用的是更长的 TTL</b>
     * （如 {@code SessionPurgeRetryRunner} 的 300s 全局锁）—— 用默认 TTL 续期等于把锁的寿命
     * <b>直接缩短</b>（下一次续租就 {@code PEXPIRE} 到 30s），与"加续租是为了不丢锁"的目的相反。
     * 本重载要求续租 TTL 与抢锁 TTL 一致；{@code renewTtl == null} 保持默认口径。
     *
     * @param renewTtl 续租时写回的 TTL（{@code null}/0/负 = 用 {@code app.ai.lease.ttl}）
     */
    public void markDriving(Lease lease, BooleanSupplier alive, TenantUser identity, Duration renewTtl) {
        if (lease == null) {
            return;
        }
        notifyResumeRegister(lease, identity);
        BooleanSupplier check = ObjectUtils.getIfNull(alive, ALWAYS_ALIVE);
        BooleanSupplier throttled = throttled(check);
        Duration interval = this.properties.getLease().getRenewInterval();
        String viewKey = viewKey(lease.key(), lease.owner());
        synchronized (this.drivingLock) {
            DrivingTask existing = this.driving.get(viewKey);
            if (existing != null && existing.epoch() == lease.epoch()) {
                return;
            }
            if (existing == null && this.driving.size() >= MAX_DRIVING_TASKS) {
                throw new IllegalStateException("Renew task capacity exhausted (max=" + MAX_DRIVING_TASKS + ")");
            }
            AutoCloseable handle = this.scheduler.schedule(() -> renewTick(lease, throttled, identity, renewTtl), interval);
            this.driving.put(viewKey, new DrivingTask(lease.epoch(), handle));
            if (existing != null) {
                closeHandle(existing.handle(), viewKey);
            }
        }
    }

    /**
     * 存活判据的<b>降频包装</b>（{@link #ALIVE_CHECK_EVERY_TICKS}）。
     *
     * <p>语义：
     * <ul>
     * <li>首拍必判（不缓存任何"活"的假设）；</li>
     * <li>判过一次"真"之后，接下来 N-1 拍直接复用"真"，不再执行调用方判据；</li>
     * <li>判过一次"假"之后<b>不再问</b>（续租任务下一拍就会停并归还租约，没有"复活"语义）；</li>
     * <li>判据抛异常不在这里吞：由 {@link #renewTickInScope} 折成"仍活着并照常续租"
     *     —— 判据读失败不得让租约停止续期。</li>
     * </ul>
     */
    private static BooleanSupplier throttled(BooleanSupplier alive) {
        if (alive == null) {
            return ALWAYS_ALIVE;
        }
        java.util.concurrent.atomic.AtomicInteger ticks = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<Boolean> lastVerdict = new java.util.concurrent.atomic.AtomicReference<>();
        return () -> {
            Boolean cached = lastVerdict.get();
            if (BooleanUtils.isFalse(cached)) {
                return false;
            }
            if (BooleanUtils.isTrue(cached)
                    && ticks.incrementAndGet() % ALIVE_CHECK_EVERY_TICKS != 0) {
                return true;
            }
            boolean verdict = alive.getAsBoolean();
            ticks.set(0);
            lastVerdict.set(verdict);
            return verdict;
        };
    }

    /**
     * 开始续租（判据身份 = 调用线程当前身份）。
     *
     * <p>兼容重载：调用方在<b>记录身份作用域内</b>登记（首轮驱动、交棒）时等价于显式传记录身份。
     * 恢复型入口应优先用三参重载把身份显式带进来。
     */
    public void markDriving(Lease lease, BooleanSupplier alive) {
        markDriving(lease, alive, RequestContextUtils.currentOrNull());
    }

    /**
     * 停掉该 key 上的续租任务（未在续租则无操作）。
     *
     * <p>续租任务按 {@code (key, owner)} 登记，本方法按<b>裸键</b>停掉该键上的<b>全部</b>
     * owner（调用方只认键）；只停某一个 owner 用 {@link #stopDriving(String, String)}。
     */
    public void stopDriving(String key) {
        if (key == null) {
            return;
        }
        String prefix = key + VIEW_SEPARATOR;
        for (String viewKey : List.copyOf(this.driving.keySet())) {
            if (viewKey.equals(key) || viewKey.startsWith(prefix)) {
                stopDrivingExact(viewKey);
            }
        }
    }

    /**
     * 停掉 {@code (key, owner)} 这一任的续租任务。
     */
    public void stopDriving(String key, String owner) {
        if (key == null) {
            return;
        }
        stopDrivingExact(viewKey(key, owner(owner)));
    }

    private void stopDrivingExact(String viewKey) {
        synchronized (this.drivingLock) {
            DrivingTask task = viewKey == null ? null : this.driving.remove(viewKey);
            if (task == null) {
                return;
            }
            closeHandle(task.handle(), viewKey);
        }
    }

    /**
     * 只有当前登记仍属于该 {@link Lease} 的 epoch 才停止；旧 epoch 的迟到 tick 不得停掉新任务。
     */
    public void stopDriving(Lease lease) {
        if (lease == null || lease.key() == null) {
            return;
        }
        String viewKey = viewKey(lease.key(), lease.owner());
        synchronized (this.drivingLock) {
            DrivingTask task = this.driving.get(viewKey);
            if (task == null || task.epoch() != lease.epoch()) {
                return;
            }
            this.driving.remove(viewKey, task);
            closeHandle(task.handle(), viewKey);
        }
    }

    private void closeHandle(AutoCloseable handle, String viewKey) {
        if (handle == null) {
            return;
        }
        try {
            handle.close();
        } catch (Exception ex) {
            log.warn("stop renew task failed key={}", viewKey, ex);
        }
    }

    private void renewTick(Lease lease, BooleanSupplier alive, TenantUser identity, Duration renewTtl) {
        // 判据 + 续租整拍都在<b>记录身份</b>里执行：续租线程没有请求身份，而判据读的是身份定键的数据。
        try (RunContextScope.Scope ignored = RunContextScope.open(identity)) {
            renewTickInScope(lease, alive, renewTtl);
        }
    }

    private void renewTickInScope(Lease lease, BooleanSupplier alive, Duration renewTtl) {
        try {
            // 判据异常 = "这一拍问不出来"，不是"驱动者已不在"：按仍活着处理并照常续租。
            // （若让异常直接落到外层 catch ⇒ 跳过整拍续租 —— 一次判据读失败就可能丢租。）
            boolean driving;
            try {
                driving = alive.getAsBoolean();
            } catch (RuntimeException ex) {
                if (LogRateLimits.shouldLog(log, org.slf4j.event.Level.WARN, "lease-liveness-probe")) {
                    log.warn("renew liveness probe failed key={} (assuming alive, renewing as usual) further occurrences may be suppressed", lease.key(), ex);
                }
                driving = true;
            }
            if (!driving) {
                log.info("renew liveness false, stopping renew and releasing lease key={} owner={} epoch={} (driver gone: terminal/thread cleanup)",
                        lease.key(), lease.owner(), lease.epoch());
                isReleased(lease);
                stopDriving(lease);
                return;
            }
            Duration ttl = renewTtl == null || renewTtl.isZero() || renewTtl.isNegative()
                    ? this.properties.getLease().getTtl() : renewTtl;
            RenewOutcome outcome = renewState(lease, ttl);
            if (outcome == RenewOutcome.RENEWED) {
                notifyResumeRegister(lease, null);
                return;
            }
            if (outcome == RenewOutcome.LOST) {
                log.warn("renew failed, dropping local lease view key={} owner={} epoch={} (another instance took over; read-only)",
                        lease.key(), lease.owner(), lease.epoch());
                this.held.remove(viewKey(lease.key(), lease.owner()), lease);
                stopDriving(lease);
                return;
            }
            // UNAVAILABLE：不知道租约还在不在 —— 视图与续租任务都保留（下一拍续上即可复工），
            // 但 authority() 已是 UNAVAILABLE ⇒ 这一拍只读不推进。
            log.warn("renew unavailable key={} owner={} epoch={} (facility error; read-only this tick, retry next)", lease.key(),
                    lease.owner(), lease.epoch());
        } catch (Exception ex) {
            // 续租是后台动作：单拍失败不杀任务，下一拍再试（TTL 三倍于间隔，容忍两拍失败）
            if (LogRateLimits.shouldLog(log, org.slf4j.event.Level.WARN, "lease-renew-tick")) {
                log.warn("renew task failed key={} epoch={} further occurrences may be suppressed", lease.key(), lease.epoch(), ex);
            }
        }
    }

    /**
     * 只读探针：该键上此刻是否有租约（不判 owner、不取号、不取租约）。
     *
     * <p>给"这个业务对象上还有没有动作在进行"这类<b>对账</b>问题用
     * （{@code ToolUnknownReconciler} 第三跳）：对账只关心"有没有锁"，不关心是谁的 ——
     * 判 owner 需要知道"期望的主人是谁"，而 UNKNOWN 场景里恰恰连主人都不可知。
     *
     * <p>设施不可用时返回 false（与"没有锁"同形）：对账的结论本来就是 UNKNOWN，
     * 探针失败只影响文案里"资源是否仍在执行"的措辞，不应把异常抛进复跑路径。
     */
    public boolean isHeld(String key) {
        if (key == null) {
            return false;
        }
        try {
            return BooleanUtils.isTrue(this.redis.hasKey(key));
        } catch (Exception ex) {
            log.warn("lease read-only probe failed key={}", key, ex);
            return false;
        }
    }

    /**
     * <b>严格读取口</b>：该键上是否有租约，异常<b>上抛</b>（不吞、不折叠成 {@code false}）。
     *
     * <p>与 {@link #isHeld(String)} 的分工：
     * <ul>
     * <li>{@link #isHeld} 是对账口径（{@code ToolUnknownReconciler} / {@code ToolResourceLocks}）：
     *     "锁还在不在"只影响文案，失败按"没有锁"降级，不抛；</li>
     * <li>本方法是<b>判死口径</b>（{@code AiController#isDeadRound} /
     *     {@code StartupResumeRunner#deadWithoutDriver}）：调用方的错误方向是"并发双跑"，
     *     "读不出来"必须能被 catch 成"可能有人持有"（fail-closed）。吞异常的 {@code false}
     *     会让一次 MOVED/TRYAGAIN/单节点故障把仍有租约的活轮判死并接管。</li>
     * </ul>
     */
    public boolean isHeldStrict(String key) {
        if (key == null) {
            return false;
        }
        return BooleanUtils.isTrue(this.redis.hasKey(key));
    }

    // ── 健康度 ──────────────────────────────────────────────────────────────

    /**
     * 租约设施自检（{@code /health} 的 {@code leaseOk} 观测面）。
     *
     * <p>每次调用都真的打一次 {@code PING}：报告的是"现在能不能用"，而不是"上一次用的时候行不行"
     * （Redis 恢复后需要能自己回绿）。中断线程上的失败同样只回答"这次探不出来"，不宣布设施坏。
     */
    public boolean isLeaseOk() {
        return BooleanUtils.isTrue(getFacilityProbe());
    }

    /**
     * 一次 {@code PING} 自证：{@link Boolean#TRUE} 正常；{@link Boolean#FALSE} 设施级失败；
     * {@code null} = <b>这次失败只是本线程被中断</b>（局部信号，不作设施结论，见
     * {@link #isLocalThreadInterrupt(Throwable)}）。
     *
     * <p>为什么要三态：探针的结论会被 {@link #isFacilityHealthy()} 写进 1s 节流的 {@code lastProbeOk}。
     * 把"中断线程上的 PING 失败"当成设施结论，等于让一个被取消的线程替整个实例宣布"设施坏了"。
     */
    private Boolean getFacilityProbe() {
        try {
            String pong = this.redis.execute((RedisCallback<String>) RedisConnection::ping);
            boolean ok = pong != null && Strings.CI.equals("PONG", pong);
            if (ok) {
                this.facilityHealthy = true;
            }
            return ok;
        } catch (Exception ex) {
            markFacilityUnhealthy(ex);
            if (LogRateLimits.shouldLog(log, org.slf4j.event.Level.WARN, "lease-facility-probe")) {
                log.warn("lease probe failed further occurrences may be suppressed", ex);
            }
            return isLocalThreadInterrupt(ex) ? null : Boolean.FALSE;
        }
    }

    @PreDestroy
    void shutdown() {
        for (String key : List.copyOf(this.driving.keySet())) {
            stopDrivingExact(key);
        }
        // 优雅停机时把本进程仍持有的租约还掉：等 TTL 到期会让接管方白等一个续租周期
        for (Lease lease : List.copyOf(this.held.values())) {
            isReleased(lease);
        }
        // 进程正在退出：墓碑随进程一起消失。不做 TTL 到期/容量淘汰式的"自动放行"——
        // 那会把 LOST 重新变成可写（见 ended 字段注）。
        this.ended.clear();
        this.endedOverflow = false;
        if (this.ownExecutor != null) {
            boolean terminated = MoreExecutors.shutdownAndAwaitTermination(this.ownExecutor,
                    RENEW_EXECUTOR_SHUTDOWN_MILLIS, TimeUnit.MILLISECONDS);
            if (!terminated) {
                log.warn("Lease renew executor did not terminate within shutdown budget pool={} role={} budgetMs={}",
                        "lease-renew", "ownExecutor", RENEW_EXECUTOR_SHUTDOWN_MILLIS);
            }
        }
    }

    // ── 内部 ────────────────────────────────────────────────────────────────

    /**
     * 视图键的分隔符：owner 由调用方给出（任务/作业级锁），必须与键名不可能混淆。
     */
    private static final String VIEW_SEPARATOR = "\0";

    /**
     * 视图/续租表的记账键：{@code key + "\0" + owner}。
     */
    static String viewKey(String key, String owner) {
        return key + VIEW_SEPARATOR + owner;
    }

    /**
     * owner 归一：缺省（null/空白）= 本实例标识。
     */
    private String owner(String owner) {
        return StringUtils.defaultIfBlank(owner, this.instanceId);
    }

    /**
     * RunStore 租约的 per-run 取号键：按租约键显式解析出的 tenant/user/runId 调用 RunStore 显式身份键。
     *
     * <p>不再从 hash tag 推导（新键形的 tag 只含 tenant/user，同用户所有 run 会共用计数器）；
     * 无 runRef（无 tag 资源锁、旧键形或非法键）返回 null。
     */
    static String epochKeyFor(String leaseKey) {
        RunKeyScope.RunRef ref = RunStore.runRefFromLeaseKey(leaseKey);
        return ref == null ? null
                : RunStore.runScopedKey(EPOCH_PREFIX, ref.tenantId(), ref.userId(), ref.runId());
    }

    /**
     * 键的 hash tag（<b>含花括号</b>，如 {@code {1:101}}）；无 tag 返回 null。
     *
     * <p>规则按 Redis 规范：第一个 {@code {} 与其后的第一个 {@code }} 之间非空才算 tag。
     * 本类只用它校验非 RunStore 带 tag 租约的 fence 与租约键<b>同槽</b>（入口闸）；
     * RunStore 租约的取号键与 fence 校验走 runRef 显式比较（{@link #epochKeyFor}）。
     */
    static String hashTagOf(String key) {
        String tag = StringUtils.substringBetween(key, "{", "}");
        return StringUtils.isEmpty(tag) ? null : "{" + tag + "}";
    }

    /**
     * 租约 TTL：非法值回退配置或 30 秒默认值，所有租约最长 7 天。
     */
    @NonNull
    private Duration effectiveLeaseTtl(Duration requested) {
        Duration configured = requested == null || requested.isZero() || requested.isNegative()
                ? this.properties.getLease().getTtl() : requested;
        Duration effective = configured == null || configured.isZero() || configured.isNegative()
                ? Duration.ofSeconds(30) : configured;
        Duration maxTtl = Duration.ofDays(7);
        return effective.compareTo(maxTtl) > 0 ? maxTtl : effective;
    }

    /**
     * 计数器 TTL = 会话内容 TTL（口子 + 固定 2h，默认 26h），至少 1ms；真实取号时续期。
     */
    private long epochTtlMillis() {
        // 下限 1ms：{@code session-ttl} 被配成 0/负时，{@code PEXPIRE 0} 会当场删掉计数器 ——
        // 那正是 N-1 要消灭的"计数器比 fence 先死"。与其它 TTL 口径统一为"至少 1ms"。
        return Math.max(1L, this.properties.getEffectiveSessionContentTtl().toMillis());
    }

    /**
     * 全局取号（<b>仅资源锁用</b>）：{@code INCR + TIME 下界 + PEXPIRE} 同一原子脚本。
     * 计数器到期重建时以当前毫秒防止 token 重用；资源锁 epoch 仍不参与 fencing。
     */
    private long nextEpoch() {
        Long epoch = this.redis.execute(NEXT_EPOCH_SCRIPT, List.of(EPOCH_KEY), String.valueOf(epochTtlMillis()));
        if (epoch == null || epoch <= 0L) {
            throw new IllegalStateException("Failed to obtain epoch (INCR " + EPOCH_KEY + " returned " + epoch + ")");
        }
        return epoch;
    }

    /**
     * {@code <epoch>|<owner>} → 租约；格式不合法返回 null（调用方按占用处理）。
     */
    private static Lease parse(String key, String raw) {
        if (raw == null) {
            return null;
        }
        // 形态：{@code <epoch>|<owner>} 或 {@code <epoch>|<owner>|<created>}
        String[] parts = raw.split(java.util.regex.Pattern.quote("|"), -1);
        if (parts.length < 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return null;
        }
        try {
            return new Lease(key, Long.parseLong(parts[0]), parts[1]);
        } catch (NumberFormatException ex) {
            log.warn("Ignoring malformed lease value key={}", key, ex);
            return null;
        }
    }

    /**
     * 抢租脚本返回值的"是否由我创建"段（{@code |1} = 创建；缺段/旧形态一律 false）。
     */
    private static boolean isCreatedFlag(String raw) {
        if (raw == null) {
            return false;
        }
        int last = raw.lastIndexOf('|');
        return last > 0 && raw.length() > last + 1 && raw.charAt(last + 1) == '1'
                && raw.indexOf('|') != last;
    }

    /**
     * 默认续租调度：<b>小型有界线程池</b>（固定线程数，随 Bean 销毁关闭），首次续租在
     * {@code interval} 之后。
     *
     * <h2>为什么不是单线程</h2>
     * 用 {@code newSingleThreadScheduledExecutor} 时：所有租约的续租任务共用一条线程。
     * 一个 Redis 命令卡到 {@code spring.data.redis.timeout}（2s）时，<b>其它所有轮次</b>的续租都被
     * 排在它后面 —— 一轮的网络抖动会波及其它轮的租约到期（丢租、被接管，双驱动/双跑）。
     * 固定 2 条线程后，单条慢命令只占一条线程，其它租约照常续期。
     *
     * <h2>为什么仍然是"有界"</h2>
     * 线程数固定，续租登记在同一监视器内限制为 {@link #MAX_DRIVING_TASKS}，满额拒绝且不产生孤儿任务。
     * {@code setRemoveOnCancelPolicy} 让 {@code release} 后的任务立刻出队，避免短命租约留垃圾。
     */
    static final class DefaultRenewScheduler implements RenewScheduler {

        private static final int RENEW_THREADS = 2;

        private final ScheduledExecutorService executor;

        DefaultRenewScheduler() {
            java.util.concurrent.ScheduledThreadPoolExecutor pool = new java.util.concurrent.ScheduledThreadPoolExecutor(
                    RENEW_THREADS, java.util.concurrent.Executors.defaultThreadFactory());
            pool.setKeepAliveTime(60L, TimeUnit.SECONDS);
            pool.allowCoreThreadTimeOut(true);
            // 取消即出队（否则每次 release 都留下一个空转的已取消任务直到原定触发时刻）。
            pool.setRemoveOnCancelPolicy(true);
            // 停机后不再执行剩余延迟任务（行为与 shutdownNow 一致）。
            pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            this.executor = pool;
        }

        @Override
        public AutoCloseable schedule(Runnable task, Duration interval) {
            long millis = Math.max(1L, interval.toMillis());
            var future = this.executor.scheduleAtFixedRate(task, millis, millis, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        }

    }

}
