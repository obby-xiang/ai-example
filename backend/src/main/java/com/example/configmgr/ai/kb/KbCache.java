package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.StringUtils;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 知识缓存门面：租户内的键族、字段名、版本与刷新权都在这里收口。
 *
 * <h2>键族（每个租户独立命名空间）</h2>
 * <ul>
 * <li>{@code kb:cache:t:<tenant>:doc:<id>}（HASH：{@code content/etag/sha/updatedAt}）—— 单篇正文；</li>
 * <li>{@code kb:cache:t:<tenant>:docs}（HASH：field = 文档 id，value = 写入代次）—— 租户文档 id 索引；</li>
 * <li>{@code kb:cache:t:<tenant>:manifest}（HASH：{@code etag/version/json}）—— 清单原文与版本；</li>
 * <li>{@code kb:cache:t:<tenant>:manifest:generation}（INCR）—— 写入/回收 fencing 代次；</li>
 * <li>{@code kb:cache:{kb:cache:t:<tenant>:manifest}:refresh:lock}（{@code SET NX PX} + token 续租）——
 * 与清单同槽的租户刷新权。</li>
 * </ul>
 *
 * <p>所有键都带合法租户段，不存在无租户的全局缓存键。
 */
@Slf4j
public class KbCache {

    public static final String KEY_ROOT = "kb:cache:t:";

    static final String F_CONTENT = "content";

    static final String F_ETAG = "etag";

    static final String F_SHA = "sha";

    static final String F_UPDATED = "updatedAt";

    static final String F_GENERATION = "generation";

    static final String F_VERSION = "version";

    static final String F_JSON = "json";

    private final KbCacheStore store;

    private final long tenantId;

    public KbCache(KbCacheStore store, long tenantId) {
        if (tenantId <= 0L) {
            throw new IllegalArgumentException("tenantId must be positive: " + tenantId);
        }
        this.store = store;
        this.tenantId = tenantId;
    }

    /**
     * 以当前请求/线程身份建立租户缓存（无身份 fail-closed）。
     */
    public KbCache(KbCacheStore store) {
        this(store, RequestContextUtils.getTenantId());
    }

    public long tenantId() {
        return this.tenantId;
    }

    public static String tenantPrefix(long tenantId) {
        if (tenantId <= 0L) {
            throw new IllegalArgumentException("tenantId must be positive: " + tenantId);
        }
        return KEY_ROOT + tenantId + ":";
    }

    public static String docKey(long tenantId, String docId) {
        return tenantPrefix(tenantId) + "doc:" + docId;
    }

    public static String docsKey(long tenantId) {
        return tenantPrefix(tenantId) + "docs";
    }

    public static String manifestKey(long tenantId) {
        return tenantPrefix(tenantId) + "manifest";
    }

    public static String generationKey(long tenantId) {
        return tenantPrefix(tenantId) + "manifest:generation";
    }

    public static String lockKey(long tenantId) {
        String manifest = manifestKey(tenantId);
        return "kb:cache:{" + manifest + "}:refresh:lock";
    }

    public String docKeyOf(String docId) {
        return docKey(this.tenantId, docId);
    }

    public String docsKey() {
        return docsKey(this.tenantId);
    }

    public String manifestKey() {
        return manifestKey(this.tenantId);
    }

    public String generationKey() {
        return generationKey(this.tenantId);
    }

    public String lockKey() {
        return lockKey(this.tenantId);
    }

    public void touchDoc(String docId) {
        this.store.touch(docKeyOf(docId));
    }

    public void touchDocIds() {
        this.store.touch(docsKey());
    }

    public void touchManifest() {
        this.store.touch(manifestKey());
    }

    public void touchGeneration() {
        this.store.touch(generationKey());
    }

    /**
     * 单篇缓存条目。
     */
    public record DocEntry(String content, String etag, String sha, String updatedAt) {
    }

    /**
     * 清单缓存条目（{@code json} = manifest 原文，供本租户实例零回源重建）。
     */
    public record ManifestEntry(String etag, String version, String json) {
    }

    public Optional<DocEntry> doc(String docId) {
        Map<String, String> hash = this.store.hashGetAll(docKeyOf(docId));
        if (MapUtils.isEmpty(hash) || !hash.containsKey(F_CONTENT)) {
            return Optional.empty();
        }
        return Optional.of(new DocEntry(hash.get(F_CONTENT), hash.get(F_ETAG),
                hash.get(F_SHA), hash.get(F_UPDATED)));
    }

    public void putDoc(String docId, DocEntry entry) {
        putDoc(docId, entry, 0L);
    }

    public void putDoc(String docId, DocEntry entry, long generation) {
        long fencedGeneration = Math.max(0L, generation);
        Map<String, String> hash = new LinkedHashMap<>();
        hash.put(F_CONTENT, entry.content());
        hash.put(F_ETAG, nullSafe(entry.etag()));
        hash.put(F_SHA, nullSafe(entry.sha()));
        hash.put(F_UPDATED, nullSafe(entry.updatedAt()));
        hash.put(F_GENERATION, String.valueOf(fencedGeneration));
        this.store.hashPutAllIfGenerationAtMost(docKeyOf(docId), F_GENERATION, fencedGeneration, hash);
    }

    /**
     * 内容未变但清单仍引用该文档时，只提升 fencing 代次；false = 正文已回收或属于更高代次。
     */
    public boolean isDocGenerationMarked(String docId, long generation) {
        return this.store.hashPutFieldIfPresentAndValueAtMost(docKeyOf(docId), F_GENERATION,
                Math.max(0L, generation));
    }

    /**
     * 删除单篇文档键（文档已从清单下线时的回收路径）。
     */
    public void deleteDoc(String docId) {
        this.store.delete(docKeyOf(docId));
    }

    /**
     * 旧刷新不能删除更高代次重新写入的正文；false = 本键由新刷新所有，保留索引待其对账。
     */
    public boolean isDocDeleted(String docId, long generation) {
        return this.store.deleteDocIfGenerationAtMost(docKeyOf(docId), F_GENERATION, Math.max(0L, generation));
    }

    /**
     * 租户文档 id 索引里的全部 id（键不存在 = 空集）。
     */
    public Set<String> docIds() {
        Set<String> ids = new LinkedHashSet<>();
        for (String id : this.store.hashGetAll(docsKey()).keySet()) {
            if (StringUtils.isNotBlank(id)) {
                ids.add(id);
            }
        }
        return CollectionUtils.isEmpty(ids) ? Set.of() : ids;
    }

    public void putDocIds(Collection<String> docIds) {
        putDocIds(docIds, 0L);
    }

    public void putDocIds(Collection<String> docIds, long generation) {
        if (CollectionUtils.isEmpty(docIds)) {
            return;
        }
        Map<String, String> fields = new LinkedHashMap<>();
        for (String id : docIds) {
            if (StringUtils.isNotBlank(id)) {
                fields.put(id, String.valueOf(Math.max(0L, generation)));
            }
        }
        if (!MapUtils.isEmpty(fields)) {
            this.store.hashPutFieldsIfValueAtMost(docsKey(), fields);
        }
    }

    public void putDocId(String docId) {
        putDocId(docId, 0L);
    }

    public void putDocId(String docId, long generation) {
        if (StringUtils.isBlank(docId)) {
            return;
        }
        putDocIds(List.of(docId), generation);
    }

    public void removeDocId(String docId) {
        if (StringUtils.isBlank(docId)) {
            return;
        }
        this.store.hashDeleteFields(docsKey(), List.of(docId));
    }

    public boolean isDocIdRemoved(String docId, long generation) {
        if (StringUtils.isBlank(docId)) {
            return true;
        }
        return this.store.hashDeleteFieldIfValueAtMost(docsKey(), docId, Math.max(0L, generation));
    }

    public Optional<ManifestEntry> manifest() {
        Map<String, String> hash = this.store.hashGetAll(manifestKey());
        if (MapUtils.isEmpty(hash) || !hash.containsKey(F_JSON)) {
            return Optional.empty();
        }
        return Optional.of(new ManifestEntry(hash.get(F_ETAG), hash.get(F_VERSION), hash.get(F_JSON)));
    }

    /**
     * manifest JSON 与通知 version 在同一个 HASH、同一条 Lua 中发布，lease token 失效时拒绝。
     */
    public boolean isManifestPublished(ManifestEntry entry, long generation, String leaseToken) {
        long fencedGeneration = Math.max(0L, generation);
        Map<String, String> hash = new LinkedHashMap<>();
        hash.put(F_ETAG, nullSafe(entry.etag()));
        hash.put(F_VERSION, nullSafe(entry.version()));
        hash.put(F_JSON, entry.json());
        hash.put(F_GENERATION, String.valueOf(fencedGeneration));
        return this.store.hashPutAllIfLeaseAndGenerationAtMost(manifestKey(), lockKey(), leaseToken,
                F_GENERATION, fencedGeneration, hash);
    }

    public String corpusVersion() {
        String version = this.store.hashGet(manifestKey(), F_VERSION);
        return StringUtils.isBlank(version) ? null : version;
    }

    public long generation() {
        String raw = this.store.get(generationKey());
        if (StringUtils.isBlank(raw)) {
            return 0L;
        }
        try {
            return Long.parseLong(StringUtils.strip(raw));
        } catch (NumberFormatException e) {
            log.warn("invalid KB cache generation value tenantId={}; treating it as 0 raw={}",
                    this.tenantId, raw, e);
            return 0L;
        }
    }

    public long nextGeneration() {
        return this.store.incr(generationKey());
    }

    public boolean lock(String token, Duration ttl) {
        return this.store.setIfAbsent(lockKey(), token, ttl);
    }

    public boolean isLockOwned(String token) {
        return Strings.CS.equals(token, this.store.get(lockKey()));
    }

    public boolean isLockRenewed(String token, Duration ttl) {
        return this.store.compareAndExpire(lockKey(), token, ttl);
    }

    public boolean isUnlocked(String token) {
        return this.store.compareAndDelete(lockKey(), token);
    }

    public boolean markDocGeneration(String docId, long generation) {
        return isDocGenerationMarked(docId, generation);
    }

    public boolean deleteDoc(String docId, long generation) {
        return isDocDeleted(docId, generation);
    }

    public boolean removeDocId(String docId, long generation) {
        return isDocIdRemoved(docId, generation);
    }

    public boolean publishManifest(ManifestEntry entry, long generation, String leaseToken) {
        return isManifestPublished(entry, generation, leaseToken);
    }

    public boolean tryLock(String token, Duration ttl) {
        return lock(token, ttl);
    }

    public boolean ownsLock(String token) {
        return isLockOwned(token);
    }

    public boolean renewLock(String token, Duration ttl) {
        return isLockRenewed(token, ttl);
    }

    public boolean unlock(String token) {
        return isUnlocked(token);
    }

    public Duration ttl(String key) {
        return this.store.ttl(key);
    }

    private static String nullSafe(String value) {
        return StringUtils.defaultString(value);
    }
}
