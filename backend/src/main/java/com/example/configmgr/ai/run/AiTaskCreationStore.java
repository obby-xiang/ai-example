package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ExecutorShutdownLifecycle;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.DependsOn;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code create_task} 的 Redis 创建槽与 owner 租约（替代业务任务表 AI 元数据）。
 *
 * <p>键形：
 * <ul>
 * <li>有 runId：{@code ai:task:create:{<tenantId>:<userId>}:run:<runId>}（与 RunStore 新键形同 tag，进入
 * {@link SessionKeyRegistry} 的 READ 续期面与 {@link RunStore#deleteRun(String)} 的 14 键原子删除）；</li>
 * <li>无 runId NEW：{@code ai:task:create:key:{<tenantId>:<userId>:key:<createIdempotencyKey>}}，
 * 只按租户+用户+幂等键隔离，不进入任何 run/全局索引。</li>
 * </ul>
 *
 * <p>单键 HASH 保存 canonical {@code key/target/taskId}、当前 {@code owner/epoch/leaseUntil} 以及
 * 恢复期间的 {@code pendingKey/pendingTarget}。所有状态迁移由单键 Lua 原子完成；内容键 TTL 为会话内容
 * TTL，owner 续期只延长 {@code leaseUntil}，不延长内容键 TTL。
 */
@Slf4j
@Component
@DependsOn("aiTaskCreationScheduler")
public class AiTaskCreationStore implements DisposableBean {

    public static final String PREFIX = "ai:task:create:";

    public static final String KEY_PREFIX = PREFIX + "key:";

    static final Duration OWNER_LEASE_TTL = Duration.ofSeconds(15);

    static final Duration OWNER_RENEW_INTERVAL = Duration.ofSeconds(5);

    static final Duration WAIT_TIMEOUT = Duration.ofSeconds(20);

    static final long INITIAL_WAIT_STEP_MILLIS = 25L;

    static final long MAX_WAIT_STEP_MILLIS = 250L;

    static final int MAX_ACTIVE_LEASE_HANDLES = 32;

    private static final Duration SHUTDOWN_BUDGET = Duration.ofSeconds(5);

    /**
     * 原子读取/创建创建槽：无键则创建并返回 STARTED；已有键按 canonical taskId 与 lease 返回对应状态。
     *
     * @param KEYS[1] 创建槽键
     * @param ARGV[1] 请求幂等 key，ARGV[2] 请求 target（NEW 为空串），ARGV[3] 新 owner，
     * ARGV[4] owner lease 毫秒，ARGV[5] 槽内容 TTL 毫秒
     */
    private static final RedisScript<List> LOAD_OR_START_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local nowParts = redis.call('TIME')
            local now = tonumber(nowParts[1]) * 1000 + math.floor(tonumber(nowParts[2]) / 1000)
            local leaseUntil = now + tonumber(ARGV[4])
            if redis.call('EXISTS', key) == 0 then
                redis.call('HSET', key, 'key', ARGV[1], 'target', ARGV[2], 'owner', ARGV[3],
                    'epoch', '1', 'leaseUntil', tostring(leaseUntil))
                redis.call('HDEL', key, 'taskId', 'pendingKey', 'pendingTarget')
                redis.call('PEXPIRE', key, ARGV[5])
                return {'STARTED', ARGV[1], ARGV[2], '', ARGV[3], '1', tostring(leaseUntil), '', ''}
            end
            local raw = redis.call('HMGET', key, 'key', 'target', 'taskId', 'owner', 'epoch',
                'leaseUntil', 'pendingKey', 'pendingTarget')
            local cKey = raw[1] or ''
            local cTarget = raw[2] or ''
            local cTaskId = raw[3] or ''
            local cOwner = raw[4] or ''
            local cEpoch = raw[5] or '0'
            local cLease = raw[6] or '0'
            local cPendingKey = raw[7] or ''
            local cPendingTarget = raw[8] or ''
            local leaseNumber = tonumber(cLease) or 0
            local status
            if cTaskId ~= '' then
                if leaseNumber > now then
                    status = 'BOUND_ACTIVE'
                else
                    status = 'BOUND_EXPIRED'
                end
                redis.call('PEXPIRE', key, ARGV[5])
            else
                if leaseNumber > now then
                    status = 'BUSY'
                else
                    status = 'EXPIRED'
                end
                redis.call('PEXPIRE', key, ARGV[5])
            end
            return {status, cKey, cTarget, cTaskId, cOwner, cEpoch, tostring(leaseNumber),
                cPendingKey, cPendingTarget}
            """, List.class);

    /**
     * 仅当 owner lease 过期且调用方持有的预期视图（owner/epoch/leaseUntil/canonical 三字段）完全匹配时
     * 以 epoch+1 接管；已绑定 taskId 只写 pendingKey/pendingTarget，不覆盖 canonical。
     *
     * @param KEYS[1] 创建槽键
     * @param ARGV[1..6] 预期 owner、epoch、leaseUntil、taskId、key、target；
     * ARGV[7] 新 owner，ARGV[8] 请求 key，ARGV[9] 请求 target，
     * ARGV[10] lease 毫秒，ARGV[11] 内容 TTL 毫秒
     */
    private static final RedisScript<List> TAKEOVER_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            if redis.call('EXISTS', key) == 0 then
                return {'MISSING', '', '', '', '', '0', '0', '', ''}
            end
            local raw = redis.call('HMGET', key, 'key', 'target', 'taskId', 'owner', 'epoch',
                'leaseUntil', 'pendingKey', 'pendingTarget')
            local cKey = raw[1] or ''
            local cTarget = raw[2] or ''
            local cTaskId = raw[3] or ''
            local cOwner = raw[4] or ''
            local cEpoch = raw[5] or '0'
            local cLease = raw[6] or '0'
            local cPendingKey = raw[7] or ''
            local cPendingTarget = raw[8] or ''
            if cOwner ~= ARGV[1] or cEpoch ~= ARGV[2] or cLease ~= ARGV[3]
                    or cTaskId ~= ARGV[4] or cKey ~= ARGV[5] or cTarget ~= ARGV[6] then
                return {'MISMATCH', cKey, cTarget, cTaskId, cOwner, cEpoch, cLease,
                    cPendingKey, cPendingTarget}
            end
            local nowParts = redis.call('TIME')
            local now = tonumber(nowParts[1]) * 1000 + math.floor(tonumber(nowParts[2]) / 1000)
            local leaseNumber = tonumber(cLease) or 0
            if leaseNumber > now then
                return {'ACTIVE', cKey, cTarget, cTaskId, cOwner, cEpoch, cLease,
                    cPendingKey, cPendingTarget}
            end
            local newEpoch = tostring((tonumber(cEpoch) or 0) + 1)
            local newLease = tostring(now + tonumber(ARGV[10]))
            if cTaskId ~= '' then
                redis.call('HSET', key, 'owner', ARGV[7], 'epoch', newEpoch, 'leaseUntil', newLease,
                    'pendingKey', ARGV[8], 'pendingTarget', ARGV[9])
                redis.call('PEXPIRE', key, ARGV[11])
                return {'TAKEN_OVER', cKey, cTarget, cTaskId, ARGV[7], newEpoch, newLease,
                    ARGV[8], ARGV[9]}
            end
            redis.call('HSET', key, 'key', ARGV[8], 'target', ARGV[9], 'owner', ARGV[7],
                'epoch', newEpoch, 'leaseUntil', newLease)
            redis.call('HDEL', key, 'pendingKey', 'pendingTarget')
            redis.call('PEXPIRE', key, ARGV[11])
            return {'TAKEN_OVER', ARGV[8], ARGV[9], '', ARGV[7], newEpoch, newLease, '', ''}
            """, List.class);

    /**
     * DB 提交前绑定 canonical taskId：仅当前 owner+epoch 可写；恢复者带 pending 时同一原子步把
     * pendingKey 提升为 canonical key、canonical target 规范化为 taskId 并清 pending。
     *
     * @param KEYS[1] 创建槽键
     * @param ARGV[1] owner，ARGV[2] epoch，ARGV[3] taskId，ARGV[4] 请求 key，ARGV[5] 内容 TTL 毫秒
     */
    private static final RedisScript<Long> BIND_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            if redis.call('EXISTS', key) == 0 then
                return 0
            end
            local raw = redis.call('HMGET', key, 'key', 'target', 'taskId', 'owner', 'epoch',
                'pendingKey', 'pendingTarget')
            local cKey = raw[1] or ''
            local cTarget = raw[2] or ''
            local cTaskId = raw[3] or ''
            local cOwner = raw[4] or ''
            local cEpoch = raw[5] or '0'
            local cPendingKey = raw[6] or ''
            if cOwner ~= ARGV[1] or cEpoch ~= ARGV[2] then
                return 0
            end
            if cTaskId == '' then
                if cPendingKey ~= '' then
                    return 0
                end
                redis.call('HSET', key, 'key', ARGV[4], 'target', ARGV[3], 'taskId', ARGV[3])
                redis.call('HDEL', key, 'pendingKey', 'pendingTarget')
                redis.call('PEXPIRE', key, ARGV[5])
                return 1
            end
            if cTaskId ~= ARGV[3] then
                return 0
            end
            if cPendingKey ~= '' then
                redis.call('HSET', key, 'key', cPendingKey, 'target', ARGV[3], 'taskId', ARGV[3])
                redis.call('HDEL', key, 'pendingKey', 'pendingTarget')
                redis.call('PEXPIRE', key, ARGV[5])
                return 1
            end
            if cKey == ARGV[4] and cTarget == ARGV[3] then
                redis.call('PEXPIRE', key, ARGV[5])
                return 1
            end
            return 0
            """, Long.class);

    /**
     * 续期 owner lease：只比对 owner+epoch 并延长 leaseUntil，<b>不</b> PEXPIRE 内容键。
     *
     * @param KEYS[1] 创建槽键
     * @param ARGV[1] owner，ARGV[2] epoch，ARGV[3] lease 毫秒
     */
    private static final RedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            if redis.call('EXISTS', key) == 0 then
                return 0
            end
            local raw = redis.call('HMGET', key, 'owner', 'epoch')
            if (raw[1] or '') ~= ARGV[1] or (raw[2] or '0') ~= ARGV[2] then
                return 0
            end
            local nowParts = redis.call('TIME')
            local now = tonumber(nowParts[1]) * 1000 + math.floor(tonumber(nowParts[2]) / 1000)
            redis.call('HSET', key, 'leaseUntil', tostring(now + tonumber(ARGV[3])))
            return 1
            """, Long.class);

    /**
     * 未绑定槽按 owner+epoch 清槽；已绑定槽只在当前尝试已拥有 canonical（无 pending）且
     * owner+epoch+canonical taskId/key/target 全匹配时清槽；同主键冲突/未提升 pending 绝不清槽。
     *
     * @param KEYS[1] 创建槽键
     * @param ARGV[1] owner，ARGV[2] epoch，ARGV[3] 预期 taskId（未绑定为空串），
     * ARGV[4] 预期 key，ARGV[5] 预期 target
     */
    private static final RedisScript<Long> ABORT_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            if redis.call('EXISTS', key) == 0 then
                return 0
            end
            local raw = redis.call('HMGET', key, 'key', 'target', 'taskId', 'owner', 'epoch',
                'pendingKey')
            local cKey = raw[1] or ''
            local cTarget = raw[2] or ''
            local cTaskId = raw[3] or ''
            local cOwner = raw[4] or ''
            local cEpoch = raw[5] or '0'
            local cPendingKey = raw[6] or ''
            if cOwner ~= ARGV[1] or cEpoch ~= ARGV[2] then
                return 0
            end
            if cTaskId == '' then
                if ARGV[3] ~= '' then
                    return 0
                end
                redis.call('DEL', key)
                return 1
            end
            if cPendingKey ~= '' then
                return 0
            end
            if ARGV[3] ~= cTaskId or ARGV[4] ~= cKey or ARGV[5] ~= cTarget then
                return 0
            end
            redis.call('DEL', key)
            return 1
            """, Long.class);

    /**
     * 主键冲突的恢复者按当前 owner+epoch CAS 清自己的 pending 并释放本尝试 lease；不触碰 canonical。
     *
     * @param KEYS[1] 创建槽键
     * @param ARGV[1] owner，ARGV[2] epoch，ARGV[3] 内容 TTL 毫秒
     */
    private static final RedisScript<Long> RELEASE_PENDING_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            if redis.call('EXISTS', key) == 0 then
                return 0
            end
            local raw = redis.call('HMGET', key, 'taskId', 'owner', 'epoch')
            if (raw[1] or '') == '' or (raw[2] or '') ~= ARGV[1] or (raw[3] or '0') ~= ARGV[2] then
                return 0
            end
            redis.call('HDEL', key, 'pendingKey', 'pendingTarget', 'owner', 'leaseUntil')
            redis.call('PEXPIRE', key, ARGV[3])
            return 1
            """, Long.class);

    /**
     * 只读视图（不改变 TTL）。
     *
     * @param KEYS[1] 创建槽键
     */
    private static final RedisScript<List> READ_SLOT_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            if redis.call('EXISTS', key) == 0 then
                return {'MISSING', '', '', '', '', '0', '0', '', ''}
            end
            local raw = redis.call('HMGET', key, 'key', 'target', 'taskId', 'owner', 'epoch',
                'leaseUntil', 'pendingKey', 'pendingTarget')
            local cTaskId = raw[3] or ''
            local cLease = raw[6] or '0'
            local nowParts = redis.call('TIME')
            local now = tonumber(nowParts[1]) * 1000 + math.floor(tonumber(nowParts[2]) / 1000)
            local leaseNumber = tonumber(cLease) or 0
            local status
            if cTaskId ~= '' then
                if leaseNumber > now then
                    status = 'BOUND_ACTIVE'
                else
                    status = 'BOUND_EXPIRED'
                end
            else
                if leaseNumber > now then
                    status = 'BUSY'
                else
                    status = 'EXPIRED'
                end
            end
            return {status, raw[1] or '', raw[2] or '', cTaskId, raw[4] or '', raw[5] or '0',
                tostring(leaseNumber), raw[7] or '', raw[8] or ''}
            """, List.class);

    private final StringRedisTemplate redis;

    private final Duration slotTtl;

    private final Duration leaseTtl;

    private final Duration renewInterval;

    private final Duration waitTimeout;

    private final long maxWaitStepMillis;

    private final ConcurrentTaskScheduler scheduler;

    private final ExecutorShutdownLifecycle shutdownLifecycle;

    private final Set<LeaseHandle> activeHandles = ConcurrentHashMap.newKeySet();

    private final Semaphore leaseCapacity = new Semaphore(MAX_ACTIVE_LEASE_HANDLES);

    private final AtomicBoolean closed = new AtomicBoolean();

    @Autowired
    public AiTaskCreationStore(StringRedisTemplate redis, AiProperties properties,
                               @Qualifier("aiTaskCreationScheduler") ConcurrentTaskScheduler scheduler,
                               @Qualifier("aiTaskCreationExecutor") ScheduledExecutorService executor) {
        this(redis, properties, scheduler, executor, OWNER_LEASE_TTL, OWNER_RENEW_INTERVAL, WAIT_TIMEOUT,
                MAX_WAIT_STEP_MILLIS);
    }

    AiTaskCreationStore(StringRedisTemplate redis, AiProperties properties, ConcurrentTaskScheduler scheduler,
                        ScheduledExecutorService executor, Duration leaseTtl, Duration renewInterval,
                        Duration waitTimeout, long maxWaitStepMillis) {
        this.redis = Objects.requireNonNull(redis, "redis must not be null");
        Objects.requireNonNull(properties, "properties must not be null");
        this.slotTtl = Objects.requireNonNull(properties.getEffectiveSessionContentTtl(), "session TTL");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
        this.leaseTtl = Objects.requireNonNull(leaseTtl, "leaseTtl must not be null");
        this.renewInterval = Objects.requireNonNull(renewInterval, "renewInterval must not be null");
        this.waitTimeout = Objects.requireNonNull(waitTimeout, "waitTimeout must not be null");
        this.maxWaitStepMillis = Math.max(1L, maxWaitStepMillis);
        this.shutdownLifecycle = new ExecutorShutdownLifecycle(List.of(Objects.requireNonNull(executor,
                "executor must not be null")), SHUTDOWN_BUDGET);
    }

    /**
     * run 级创建槽键（RunStore 新键形 {@code prefix{tenantId:userId}:run:<runId>}）。
     */
    public static String runSlotKey(String runId) {
        return RunKeyScope.tenantUserScoped(PREFIX, runId);
    }

    /**
     * 无 runId NEW 的键级槽：{@code ai:task:create:key:{<tenantId>:<userId>:key:<idempotencyKey>}}。
     */
    public static String keySlotKey(String idempotencyKey) {
        if (StringUtils.isBlank(idempotencyKey)) {
            throw new IllegalArgumentException("idempotency key must not be blank");
        }
        if (Strings.CS.containsAny(idempotencyKey, "{", "}")) {
            throw new IllegalArgumentException("idempotency key must not contain braces");
        }
        return KEY_PREFIX + "{" + TenantKeyScope.currentSegment() + "key:" + idempotencyKey + "}";
    }

    public String newOwnerToken() {
        return UUID.randomUUID().toString();
    }

    /**
     * 原子读取/创建创建槽。
     */
    public SlotView loadOrStart(String slotKey, String key, String target, String owner) {
        requireNonBlank(slotKey, "slotKey");
        requireNonBlank(key, "key");
        requireNonBlank(owner, "owner");
        List<?> raw = executeList(LOAD_OR_START_SCRIPT, List.of(slotKey), "Task creation slot could not be loaded",
                key, StringUtils.defaultString(target), owner, String.valueOf(this.leaseTtl.toMillis()),
                String.valueOf(this.slotTtl.toMillis()));
        return parseSlot(raw);
    }

    /**
     * 只读当前创建槽（不延长 TTL）。
     */
    public SlotView readSlot(String slotKey) {
        requireNonBlank(slotKey, "slotKey");
        return parseSlot(executeList(READ_SLOT_SCRIPT, List.of(slotKey), "Task creation slot could not be read"));
    }

    /**
     * 在预期 owner/epoch/leaseUntil/canonical 匹配且 lease 已过期时接管创建尝试。
     */
    public TakeoverResult takeover(String slotKey, SlotView expected, String newOwner, String key, String target) {
        requireNonBlank(slotKey, "slotKey");
        Objects.requireNonNull(expected, "expected slot must not be null");
        requireNonBlank(newOwner, "owner");
        requireNonBlank(key, "key");
        List<?> raw = executeList(TAKEOVER_SCRIPT, List.of(slotKey), "Task creation slot takeover failed",
                StringUtils.defaultString(expected.owner()), Long.toString(expected.epoch()),
                Long.toString(expected.leaseUntil()), StringUtils.defaultString(expected.taskId()),
                StringUtils.defaultString(expected.key()), StringUtils.defaultString(expected.target()),
                newOwner, key, StringUtils.defaultString(target), String.valueOf(this.leaseTtl.toMillis()),
                String.valueOf(this.slotTtl.toMillis()));
        SlotView view = parseSlot(raw);
        return new TakeoverResult(Strings.CS.equals("TAKEN_OVER", view.rawStatus()), view);
    }

    /**
     * DB 提交前绑定 canonical taskId（恢复尝试同时提升 pending）。
     */
    public boolean isTaskIdBound(String slotKey, String owner, long epoch, long taskId, String key) {
        requireNonBlank(slotKey, "slotKey");
        requireNonBlank(owner, "owner");
        requireNonBlank(key, "key");
        if (taskId <= 0L || epoch <= 0L) {
            return false;
        }
        Long result = executeLong(BIND_SCRIPT, List.of(slotKey), "Task creation slot bind failed",
                owner, Long.toString(epoch), Long.toString(taskId), key, String.valueOf(this.slotTtl.toMillis()));
        return result != null && Objects.equals(result, 1L);
    }

    /**
     * 续期当前尝试的 owner lease（不延长内容键 TTL）。
     */
    public boolean isOwnerLeaseRenewed(String slotKey, String owner, long epoch) {
        if (StringUtils.isBlank(slotKey) || StringUtils.isBlank(owner) || epoch <= 0L) {
            return false;
        }
        try {
            Long result = executeLong(RENEW_SCRIPT, List.of(slotKey), "Task creation owner lease renew failed",
                    owner, Long.toString(epoch), String.valueOf(this.leaseTtl.toMillis()));
            return result != null && Objects.equals(result, 1L);
        } catch (AiStateUnavailableException ex) {
            log.warn("Task creation owner lease renew failed slotKey={} epoch={}", slotKey, epoch, ex);
            return false;
        }
    }

    /**
     * 确定失败/回滚时清理创建槽：未绑定按 owner+epoch；已绑定仅当当前尝试已拥有 canonical（无 pending）
     * 且预期 canonical 三元组完全匹配。
     */
    public boolean isAborted(String slotKey, String owner, long epoch, Long expectedTaskId, String expectedKey,
                             String expectedTarget) {
        if (StringUtils.isBlank(slotKey) || StringUtils.isBlank(owner) || epoch <= 0L) {
            return false;
        }
        String taskId = expectedTaskId == null ? "" : Long.toString(expectedTaskId);
        Long result = executeLong(ABORT_SCRIPT, List.of(slotKey), "Task creation slot abort failed",
                owner, Long.toString(epoch), taskId, StringUtils.defaultString(expectedKey),
                StringUtils.defaultString(expectedTarget));
        return result != null && Objects.equals(result, 1L);
    }

    /**
     * 未绑定尝试的 abort 便捷入口。
     */
    public boolean isUnboundAborted(String slotKey, String owner, long epoch, String key, String target) {
        return isAborted(slotKey, owner, epoch, null, key, target);
    }

    /**
     * 主键冲突的恢复者只清自己的 pending 并释放本次 lease，保留 canonical winner。
     */
    public boolean isPendingClearedAndReleased(String slotKey, String owner, long epoch) {
        if (StringUtils.isBlank(slotKey) || StringUtils.isBlank(owner) || epoch <= 0L) {
            return false;
        }
        Long result = executeLong(RELEASE_PENDING_SCRIPT, List.of(slotKey), "Task creation pending cleanup failed",
                owner, Long.toString(epoch), String.valueOf(this.slotTtl.toMillis()));
        return result != null && Objects.equals(result, 1L);
    }

    /**
     * 为单次创建尝试启动续租句柄；句柄必须在本次尝试 finally 中关闭。
     */
    public LeaseHandle startLease(String slotKey, String owner, long epoch) {
        requireNonBlank(slotKey, "slotKey");
        requireNonBlank(owner, "owner");
        if (this.closed.get()) {
            throw new AiStateUnavailableException("Task creation scheduler is closed");
        }
        if (!this.leaseCapacity.tryAcquire()) {
            log.warn("Task creation owner lease capacity exhausted active={} max={}",
                    this.activeHandles.size(), MAX_ACTIVE_LEASE_HANDLES);
            throw new AiStateUnavailableException(
                    "Task creation owner lease capacity exhausted max=" + MAX_ACTIVE_LEASE_HANDLES);
        }
        LeaseHandle handle = new LeaseHandle(slotKey, owner, epoch);
        this.activeHandles.add(handle);
        if (this.closed.get()) {
            handle.close();
            throw new AiStateUnavailableException("Task creation scheduler is closed");
        }
        try {
            long intervalMillis = Math.max(1L, this.renewInterval.toMillis());
            ScheduledFuture<?> future = this.scheduler.scheduleWithFixedDelay(() -> renewHandle(handle),
                    intervalMillis);
            handle.attach(future);
            return handle;
        } catch (RuntimeException ex) {
            handle.close();
            if (ex instanceof AiStateUnavailableException stateUnavailable) {
                throw stateUnavailable;
            }
            throw new AiStateUnavailableException("Task creation owner lease could not be scheduled", ex);
        }
    }

    /**
     * 有界等待截止时间（单调时钟纳秒）。
     */
    public long newWaitDeadlineNanos() {
        return System.nanoTime() + this.waitTimeout.toNanos();
    }

    /**
     * 超时走既有 {@code AI_REDIS_UNAVAILABLE} 口径。
     */
    public void ensureWaitBudget(long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            throw new AiStateUnavailableException(
                    "Timed out waiting for the task creation slot to become available");
        }
    }

    /**
     * 退避/抖动等待后重试；总超时或中断按既有不可用失败口径抛出。
     */
    public void waitBeforeRetry(int attempt, long deadlineNanos) {
        ensureWaitBudget(deadlineNanos);
        long remainingNanos = deadlineNanos - System.nanoTime();
        long base = Math.min(this.maxWaitStepMillis, INITIAL_WAIT_STEP_MILLIS << Math.min(attempt, 4));
        long jitter = ThreadLocalRandom.current().nextLong(base / 2 + 1);
        long sleepMillis = Math.max(1L, Math.min(base / 2 + jitter,
                Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))));
        try {
            Thread.sleep(sleepMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AiStateUnavailableException("Interrupted while waiting for task creation slot", ex);
        }
    }

    @Override
    public void destroy() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        try {
            for (LeaseHandle handle : List.copyOf(this.activeHandles)) {
                handle.close();
            }
            this.activeHandles.clear();
        } finally {
            this.shutdownLifecycle.close();
        }
    }

    private void renewHandle(LeaseHandle handle) {
        if (handle.isClosed()) {
            return;
        }
        boolean renewed = isOwnerLeaseRenewed(handle.slotKey(), handle.owner(), handle.epoch());
        if (!renewed && !handle.isClosed()) {
            log.warn("Task creation owner lease lost; stopping renewal slotKey={} epoch={}",
                    handle.slotKey(), handle.epoch());
            handle.close();
        }
    }

    private List<?> executeList(RedisScript<List> script, List<String> keys, String failureMessage,
                                Object... args) {
        try {
            List<?> result = this.redis.execute(script, keys, args);
            if (result == null || result.size() < 9) {
                throw new AiStateUnavailableException(failureMessage + " (malformed script result)");
            }
            return result;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException(failureMessage, ex);
        }
    }

    private Long executeLong(RedisScript<Long> script, List<String> keys, String failureMessage, Object... args) {
        try {
            return this.redis.execute(script, keys, args);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException(failureMessage, ex);
        }
    }

    private static SlotView parseSlot(List<?> raw) {
        String rawStatus = String.valueOf(raw.getFirst());
        Status status = Status.fromWire(rawStatus);
        String key = String.valueOf(raw.get(1));
        String target = String.valueOf(raw.get(2));
        String taskId = String.valueOf(raw.get(3));
        String owner = String.valueOf(raw.get(4));
        long epoch = parseLong(raw.get(5), "epoch");
        long leaseUntil = parseLong(raw.get(6), "leaseUntil");
        String pendingKey = String.valueOf(raw.get(7));
        String pendingTarget = String.valueOf(raw.get(8));
        return new SlotView(status, rawStatus, key, target, taskId, owner, epoch, leaseUntil,
                pendingKey, pendingTarget);
    }

    private static long parseLong(Object value, String field) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ex) {
            log.warn("Task creation slot field is not a valid number field={}", field, ex);
            throw new AiStateUnavailableException(
                    "Task creation slot contains an invalid numeric field: " + field, ex);
        }
    }

    private static void requireNonBlank(String value, String name) {
        if (StringUtils.isBlank(value)) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    /**
     * 创建槽状态。
     */
    public enum Status {
        STARTED,
        BUSY,
        EXPIRED,
        BOUND_ACTIVE,
        BOUND_EXPIRED,
        TAKEN_OVER,
        MISMATCH,
        ACTIVE,
        MISSING;

        static Status fromWire(String wire) {
            for (Status status : values()) {
                if (Strings.CS.equals(status.name(), wire)) {
                    return status;
                }
            }
            return MISMATCH;
        }
    }

    /**
     * 创建槽只读视图（canonical 三字段 + owner lease + 恢复 pending）。
     */
    public record SlotView(Status status, String rawStatus, String key, String target, String taskId, String owner,
                           long epoch, long leaseUntil, String pendingKey, String pendingTarget) {

        public boolean hasTaskId() {
            return StringUtils.isNotBlank(this.taskId);
        }

        public Long taskIdAsLong() {
            if (!hasTaskId()) {
                return null;
            }
            try {
                return Long.valueOf(this.taskId);
            } catch (NumberFormatException ex) {
                log.warn("Task creation slot field is not a valid number field=taskId", ex);
                throw new AiStateUnavailableException(
                        "Task creation slot contains an invalid numeric field: taskId", ex);
            }
        }
    }

    /**
     * 接管结果。
     */
    public record TakeoverResult(boolean takenOver, SlotView view) {
    }

    /**
     * 单次创建尝试的 owner 续租句柄。
     */
    public final class LeaseHandle implements AutoCloseable {

        private final String slotKey;

        private final String owner;

        private final long epoch;

        private final AtomicBoolean handleClosed = new AtomicBoolean();

        private volatile ScheduledFuture<?> future;

        private LeaseHandle(String slotKey, String owner, long epoch) {
            this.slotKey = slotKey;
            this.owner = owner;
            this.epoch = epoch;
        }

        private void attach(ScheduledFuture<?> scheduled) {
            this.future = scheduled;
            if (this.handleClosed.get() && scheduled != null) {
                scheduled.cancel(false);
            }
        }

        public String slotKey() {
            return this.slotKey;
        }

        public String owner() {
            return this.owner;
        }

        public long epoch() {
            return this.epoch;
        }

        public boolean isClosed() {
            return this.handleClosed.get();
        }

        @Override
        public void close() {
            if (!this.handleClosed.compareAndSet(false, true)) {
                return;
            }
            activeHandles.remove(this);
            leaseCapacity.release();
            ScheduledFuture<?> scheduled = this.future;
            if (scheduled != null) {
                scheduled.cancel(false);
            }
        }
    }

}
