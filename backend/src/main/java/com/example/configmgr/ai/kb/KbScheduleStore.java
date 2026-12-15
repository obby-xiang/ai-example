package com.example.configmgr.ai.kb;

import java.util.List;

/**
 * KB 共享调度元数据（真实活动 / 到期检查 / 最近源刷新尝试）。
 *
 * <p>只作调度提示，不是语料事实；所有键同槽 {@code {kb:schedule}}：
 * <ul>
 * <li>{@code kb:cache:{kb:schedule}:active}：真实活动 ZSET（member=tenantId，score=最近真实活动毫秒）；</li>
 * <li>{@code kb:cache:{kb:schedule}:due}：下次版本检查 ZSET（member=tenantId，score=毫秒）；</li>
 * <li>{@code kb:cache:{kb:schedule}:last-refresh}：源刷新尝试时间 HASH；</li>
 * <li>leader 租约 {@code kb:cache:{kb:schedule}:lease} 与 fence {@code kb:cache:{kb:schedule}:fence}。</li>
 * </ul>
 */
public interface KbScheduleStore {

    String ACTIVE_KEY = "kb:cache:{kb:schedule}:active";

    String DUE_KEY = "kb:cache:{kb:schedule}:due";

    String LAST_REFRESH_KEY = "kb:cache:{kb:schedule}:last-refresh";

    String LEADER_LEASE_KEY = "kb:cache:{kb:schedule}:lease";

    String LEADER_FENCE_KEY = "kb:cache:{kb:schedule}:fence";

    long ACTIVITY_TTL_MILLIS = 24L * 60L * 60L * 1000L;

    record DueTenant(long tenantId, double score) {
    }

    record ActiveTenant(long tenantId, double score) {
    }

    /**
     * 真实请求/管理 reload 登记：active 续期 24h，due 首次 NX now，last-refresh 仅存在时续期。
     */
    void registerActivity(long tenantId, long nowMillis);

    List<DueTenant> dueBefore(long nowMillis, int limit);

    /**
     * 仅当 due 成员仍存在时推进到未来，避免复活已被 inactive 清理的租户。
     */
    void advanceDue(long tenantId, long nextMillis);

    Long lastRefreshAt(long tenantId);

    /**
     * 记录源刷新尝试时间；仅当 active 存在且 PTTL &gt; 0 时写入字段，不延长 active 生命周期；
     * last-refresh 键 TTL 只增不减（取当前与 active 剩余 TTL 的较大值）。
     */
    void touchLastRefreshAttempt(long tenantId, long nowMillis);

    List<ActiveTenant> expiredActive(long cutoffExclusiveMillis, int limit);

    /**
     * Lua 条件删除：active score 未变化才同时删除 active/due/last-refresh，保护已续期 member。
     */
    boolean removeInactiveIfScore(long tenantId, double expectedScore);
}
