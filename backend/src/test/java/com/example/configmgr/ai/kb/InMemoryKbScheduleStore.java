package com.example.configmgr.ai.kb;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内 {@link KbScheduleStore} 测试替身：保留 score、due NX、条件删除与 last-refresh 语义。
 */
final class InMemoryKbScheduleStore implements KbScheduleStore {

    final Map<Long, Double> active = new ConcurrentHashMap<>();

    final Map<Long, Double> due = new ConcurrentHashMap<>();

    final Map<Long, Long> lastRefresh = new ConcurrentHashMap<>();

    private final Map<Long, Long> activeExpiresAt = new ConcurrentHashMap<>();

    private volatile long lastRefreshKeyExpiresAt = Long.MIN_VALUE;

    @Override
    public void registerActivity(long tenantId, long nowMillis) {
        this.active.put(tenantId, (double) nowMillis);
        this.activeExpiresAt.put(tenantId, nowMillis + KbScheduleStore.ACTIVITY_TTL_MILLIS);
        this.due.putIfAbsent(tenantId, (double) nowMillis);
        if (!this.lastRefresh.isEmpty()) {
            long candidate = nowMillis + KbScheduleStore.ACTIVITY_TTL_MILLIS;
            synchronized (this) {
                if (candidate > this.lastRefreshKeyExpiresAt) {
                    this.lastRefreshKeyExpiresAt = candidate;
                }
            }
        }
    }

    @Override
    public List<DueTenant> dueBefore(long nowMillis, int limit) {
        return this.due.entrySet().stream()
                .filter(entry -> entry.getValue() <= nowMillis)
                .sorted(Comparator.<Map.Entry<Long, Double>>comparingDouble(Map.Entry::getValue)
                        .thenComparing(entry -> Long.toString(entry.getKey())))
                .limit(Math.max(0, limit))
                .map(entry -> new DueTenant(entry.getKey(), entry.getValue()))
                .toList();
    }

    @Override
    public void advanceDue(long tenantId, long nextMillis) {
        if (this.due.containsKey(tenantId)) {
            this.due.put(tenantId, (double) nextMillis);
        }
    }

    @Override
    public Long lastRefreshAt(long tenantId) {
        return this.lastRefresh.get(tenantId);
    }

    @Override
    public void touchLastRefreshAttempt(long tenantId, long nowMillis) {
        Long activeExpiry = this.activeExpiresAt.get(tenantId);
        if (!this.active.containsKey(tenantId) || activeExpiry == null || activeExpiry <= nowMillis) {
            return;
        }
        this.lastRefresh.put(tenantId, nowMillis);
        synchronized (this) {
            if (activeExpiry > this.lastRefreshKeyExpiresAt) {
                this.lastRefreshKeyExpiresAt = activeExpiry;
            }
        }
    }

    void activeExpireAt(long tenantId, long expiresAtMillis) {
        this.activeExpiresAt.put(tenantId, expiresAtMillis);
    }

    long lastRefreshKeyExpiresAt() {
        return this.lastRefreshKeyExpiresAt == Long.MIN_VALUE ? 0L : this.lastRefreshKeyExpiresAt;
    }

    @Override
    public List<ActiveTenant> expiredActive(long cutoffExclusiveMillis, int limit) {
        return this.active.entrySet().stream()
                .filter(entry -> entry.getValue() < cutoffExclusiveMillis)
                .sorted(Comparator.<Map.Entry<Long, Double>>comparingDouble(Map.Entry::getValue)
                        .thenComparing(entry -> Long.toString(entry.getKey())))
                .limit(Math.max(0, limit))
                .map(entry -> new ActiveTenant(entry.getKey(), entry.getValue()))
                .toList();
    }

    @Override
    public boolean removeInactiveIfScore(long tenantId, double expectedScore) {
        Double current = this.active.get(tenantId);
        if (current == null || !current.equals(expectedScore)) {
            return false;
        }
        this.active.remove(tenantId);
        this.activeExpiresAt.remove(tenantId);
        this.due.remove(tenantId);
        this.lastRefresh.remove(tenantId);
        return true;
    }

    Map<Long, Double> activeSnapshot() {
        return new LinkedHashMap<>(this.active);
    }

    List<Long> activeTenants() {
        List<Long> ids = new ArrayList<>(this.active.keySet());
        ids.sort(Long::compareTo);
        return ids;
    }
}
