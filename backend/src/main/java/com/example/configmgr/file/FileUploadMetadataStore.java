package com.example.configmgr.file;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 通用上传元数据（Redis）：键与记录均含 tenantId + userId + fileId，保存原始文件名、大小、摘要、
 * 状态（AVAILABLE/CONSUMING/SETTLED/DELETING）、taskId/defCode/kind/批次与 TTL。
 *
 * <p>元数据 SET、到期索引 ZSET 与 owner 反向指针在同一个同槽（{@code {upload}} hash tag）Lua 内
 * 原子写入；消费与释放同时续写元数据、owner 与索引成员 score，使可重试期间三者不会提前失效。
 * 索引不设固定 TTL，score 只表达成员到期时间，空索引由清理脚本维护。到期清理只删除未被
 * TaskFile 引用的物理文件，删除失败保留索引待下轮重试；启动/周期对账通过共享同槽扫描代次与
 * 已处理文件标记跨实例/跨轮推进有界目录批次，目录枚举顺序任意且不排序，整目录完整枚举完成后
 * 才删除该代次标记并重置，补齐 store 后未 save 的孤儿文件与缺失索引。
 */
@Slf4j
@Component
public class FileUploadMetadataStore {

    public static final String STATUS_AVAILABLE = "AVAILABLE";

    public static final String STATUS_CONSUMING = "CONSUMING";

    public static final String STATUS_SETTLED = "SETTLED";

    /**
     * 已被受保护的导入临时清理转为删除中：consume/upload 拒绝该状态，物理删除失败时保留记录供有界清理重试。
     */
    public static final String STATUS_DELETING = "DELETING";

    public static final Duration METADATA_TTL = Duration.ofHours(2);

    private static final String HASH_TAG = "{upload}";

    private static final String KEY_PREFIX = "file:upload:" + HASH_TAG + ":";

    private static final String OWNER_PREFIX = KEY_PREFIX + "owner:";

    /**
     * 到期索引键（与元数据同槽，供同槽 Lua 原子写入）。
     */
    public static final String INDEX_KEY = KEY_PREFIX + "index";

    /**
     * 共享物理孤儿扫描代次与已处理标记哈希（与元数据同槽）：generation 字段保存当前代次 UUID，
     * processed 前缀字段保存该代次已处理文件名，整体带 24 小时 TTL。
     */
    public static final String ORPHAN_SCAN_KEY = KEY_PREFIX + "orphan-scan";

    static final String ORPHAN_SCAN_GENERATION_FIELD = "generation";

    static final Duration ORPHAN_SCAN_TTL = Duration.ofHours(24);

    private static final String ORPHAN_PROCESSED_PREFIX = "p:";

    private static final int CLEANUP_BATCH = 100;

    private static final long RESCHEDULE_DELAY_MS = 60_000L;

    private static final RedisScript<Long> SAVE_SCRIPT = new DefaultRedisScript<>("""
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            redis.call('ZADD', KEYS[2], ARGV[4], ARGV[3])
            redis.call('SET', KEYS[3], ARGV[5], 'PX', ARGV[2])
            return 1
            """, Long.class);

    private static final RedisScript<String> CONSUME_SCRIPT = new DefaultRedisScript<>("""
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 'MISSING' end
            local ok, m = pcall(cjson.decode, raw)
            if not ok or type(m) ~= 'table' then return 'MISSING' end
            if tostring(m.tenantId) ~= ARGV[1] or tostring(m.userId) ~= ARGV[2]
                    or tostring(m.fileId) ~= ARGV[3] then return 'IDENTITY' end
            if m.status == 'SETTLED' then
              if tostring(m.taskId) == ARGV[4] and tostring(m.defCode) == ARGV[5]
                      and tostring(m.kind) == ARGV[6] then return 'ALREADY_SETTLED' end
              return 'CONFLICT'
            end
            if m.status == 'CONSUMING' then
              if tostring(m.taskId) == ARGV[4] and tostring(m.defCode) == ARGV[5]
                      and tostring(m.kind) == ARGV[6] then return 'SAME_TARGET_IN_PROGRESS' end
              return 'CONFLICT'
            end
            if m.status ~= 'AVAILABLE' then return 'CONFLICT' end
            m.status = 'CONSUMING'
            m.taskId = ARGV[4]
            m.defCode = ARGV[5]
            m.kind = ARGV[6]
            m.batchId = ARGV[7]
            redis.call('SET', KEYS[1], cjson.encode(m), 'PX', ARGV[8])
            redis.call('ZADD', KEYS[2], ARGV[9], ARGV[10])
            redis.call('SET', KEYS[3], ARGV[11], 'PX', ARGV[8])
            return 'CONSUMED'
            """, String.class);

    private static final RedisScript<String> CONSUME_FOR_IMPORT_SCRIPT = new DefaultRedisScript<>("""
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 'MISSING' end
            local ok, m = pcall(cjson.decode, raw)
            if not ok or type(m) ~= 'table' then return 'MISSING' end
            if tostring(m.tenantId) ~= ARGV[1] or tostring(m.userId) ~= ARGV[2]
                    or tostring(m.fileId) ~= ARGV[3] then return 'IDENTITY' end
            if m.status == 'SETTLED' then return 'CONFLICT' end
            if m.status == 'CONSUMING' then
              if tostring(m.taskId) ~= ARGV[4] or tostring(m.defCode) ~= ARGV[5]
                      or tostring(m.kind) ~= ARGV[6] then return 'CONFLICT' end
            elseif m.status ~= 'AVAILABLE' then
              return 'CONFLICT'
            end
            m.status = 'CONSUMING'
            m.taskId = ARGV[4]
            m.defCode = ARGV[5]
            m.kind = ARGV[6]
            m.batchId = ARGV[7]
            redis.call('SET', KEYS[1], cjson.encode(m), 'PX', ARGV[8])
            redis.call('ZADD', KEYS[2], ARGV[9], ARGV[10])
            redis.call('SET', KEYS[3], ARGV[11], 'PX', ARGV[8])
            return 'CONSUMED'
            """, String.class);

    private static final RedisScript<String> BEGIN_DELETE_SCRIPT = new DefaultRedisScript<>("""
            -- UPLOAD_BEGIN_DELETE: 同槽复核元数据状态/目标/owner 后才原子转 DELETING
            -- KEYS: metadata / index / metadata-owner / candidate-owner-set
            -- ARGV: tenantId, userId, fileId, ownerValue, taskId, batchId, kind, candidateMember,
            --       ttlMs, nowScore, indexMember
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 'MISSING' end
            local ok, m = pcall(cjson.decode, raw)
            if not ok or type(m) ~= 'table' then return 'MISSING' end
            if tostring(m.tenantId) ~= ARGV[1] or tostring(m.userId) ~= ARGV[2]
                    or tostring(m.fileId) ~= ARGV[3] then return 'CONFLICT' end
            if redis.call('GET', KEYS[3]) ~= ARGV[4] then return 'CONFLICT' end
            if m.status == 'AVAILABLE' then
              -- AVAILABLE 允许清理
            elseif m.status == 'CONSUMING' then
              if tostring(m.taskId) ~= ARGV[5] or tostring(m.batchId) ~= ARGV[6]
                      or tostring(m.kind) ~= ARGV[7] then return 'CONFLICT' end
            elseif m.status == 'DELETING' then
              if m.taskId ~= nil and m.taskId ~= cjson.null and tostring(m.taskId) ~= ARGV[5] then
                return 'CONFLICT'
              end
              if m.batchId ~= nil and m.batchId ~= cjson.null and tostring(m.batchId) ~= ARGV[6] then
                return 'CONFLICT'
              end
              if m.kind ~= nil and m.kind ~= cjson.null and tostring(m.kind) ~= ARGV[7] then
                return 'CONFLICT'
              end
            else
              return 'CONFLICT'
            end
            local count = redis.call('SCARD', KEYS[4])
            if count > 0 then
              if count ~= 1 or redis.call('SISMEMBER', KEYS[4], ARGV[8]) == 0 then
                return 'CONFLICT'
              end
            end
            m.status = 'DELETING'
            redis.call('SET', KEYS[1], cjson.encode(m), 'PX', ARGV[9])
            redis.call('ZADD', KEYS[2], ARGV[10], ARGV[11])
            redis.call('PEXPIRE', KEYS[3], ARGV[9])
            return 'DELETING'
            """, String.class);

    private static final RedisScript<Long> DISCARD_SCRIPT = new DefaultRedisScript<>("""
            redis.call('DEL', KEYS[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            redis.call('DEL', KEYS[3])
            if redis.call('ZCARD', KEYS[2]) == 0 then
              redis.call('DEL', KEYS[2])
            end
            return 1
            """, Long.class);

    private static final RedisScript<String> RELEASE_SCRIPT = new DefaultRedisScript<>("""
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 'MISSING' end
            local ok, m = pcall(cjson.decode, raw)
            if not ok or type(m) ~= 'table' then return 'MISSING' end
            if m.status ~= 'CONSUMING' then return 'NOOP' end
            if tostring(m.taskId) ~= ARGV[1] or tostring(m.batchId) ~= ARGV[2] then return 'NOOP' end
            m.status = 'AVAILABLE'
            m.taskId = cjson.null
            m.defCode = cjson.null
            m.kind = cjson.null
            m.batchId = cjson.null
            redis.call('SET', KEYS[1], cjson.encode(m), 'PX', ARGV[3])
            redis.call('ZADD', KEYS[2], ARGV[4], ARGV[5])
            redis.call('SET', KEYS[3], ARGV[6], 'PX', ARGV[3])
            return 'RELEASED'
            """, String.class);

    private static final RedisScript<Long> REPAIR_INDEX_SCRIPT = new DefaultRedisScript<>("""
            -- UPLOAD_INDEX_REPAIR
            if not redis.call('ZSCORE', KEYS[1], ARGV[1]) then
              redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
              return 1
            end
            return 0
            """, Long.class);

    private static final RedisScript<Long> REMOVE_INDEX_SCRIPT = new DefaultRedisScript<>("""
            redis.call('ZREM', KEYS[1], ARGV[1])
            if redis.call('ZCARD', KEYS[1]) == 0 then
              redis.call('DEL', KEYS[1])
            end
            return 1
            """, Long.class);

    private static final RedisScript<Long> REMOVE_INDEX_OWNER_SCRIPT = new DefaultRedisScript<>("""
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('DEL', KEYS[2])
            if redis.call('ZCARD', KEYS[1]) == 0 then
              redis.call('DEL', KEYS[1])
            end
            return 1
            """, Long.class);

    private static final RedisScript<String> ORPHAN_SCAN_ENSURE_SCRIPT = new DefaultRedisScript<>("""
            local generation = redis.call('HGET', KEYS[1], 'generation')
            if not generation then
              generation = ARGV[1]
              redis.call('HSET', KEYS[1], 'generation', generation)
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return generation
            """, String.class);

    private static final RedisScript<Long> ORPHAN_SCAN_MARK_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1] then
              return 0
            end
            redis.call('HSET', KEYS[1], ARGV[2], '1')
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    private static final RedisScript<Long> ORPHAN_SCAN_RESET_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1] then
              return 0
            end
            redis.call('UNLINK', KEYS[1])
            return 1
            """, Long.class);

    private static final RedisScript<String> SETTLE_SCRIPT = new DefaultRedisScript<>("""
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 'MISSING' end
            local ok, m = pcall(cjson.decode, raw)
            if not ok or type(m) ~= 'table' then return 'MISSING' end
            if tostring(m.taskId) ~= ARGV[1] or tostring(m.defCode) ~= ARGV[2]
                    or tostring(m.batchId) ~= ARGV[3] then return 'MISMATCH' end
            redis.call('DEL', KEYS[1])
            return 'SETTLED'
            """, String.class);

    private final StringRedisTemplate redis;

    public FileUploadMetadataStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public record FileUploadMetadata(
            @JsonProperty("tenantId") long tenantId,
            @JsonProperty("userId") long userId,
            @JsonProperty("fileId") String fileId,
            @JsonProperty("originalName") String originalName,
            @JsonProperty("size") long size,
            @JsonProperty("digest") String digest,
            @JsonProperty("status") String status,
            @JsonProperty("taskId") Long taskId,
            @JsonProperty("defCode") String defCode,
            @JsonProperty("kind") String kind,
            @JsonProperty("batchId") String batchId) {
    }

    public record ConsumeResult(Outcome outcome, FileUploadMetadata metadata) {

        public enum Outcome {
            CONSUMED, ALREADY_SETTLED, SAME_TARGET_IN_PROGRESS, CONFLICT, MISSING, IDENTITY
        }
    }

    public static String key(long tenantId, long userId, String fileId) {
        return KEY_PREFIX + tenantId + ":" + userId + ":" + fileId;
    }

    public static String ownerKey(String fileId) {
        return OWNER_PREFIX + fileId;
    }

    public void save(FileUploadMetadata metadata) {
        String json;
        try {
            json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(metadata);
        } catch (Exception ex) {
            log.warn("Failed to serialize file upload metadata; upload will be rejected", ex);
            throw new IllegalStateException("File metadata could not be serialized", ex);
        }
        long ttlMs = METADATA_TTL.toMillis();
        String member = indexMember(metadata.tenantId(), metadata.userId(), metadata.fileId());
        String owner = metadata.tenantId() + ":" + metadata.userId();
        this.redis.execute(SAVE_SCRIPT, List.of(key(metadata.tenantId(), metadata.userId(), metadata.fileId()),
                        INDEX_KEY, ownerKey(metadata.fileId())), json, String.valueOf(ttlMs), member,
                String.valueOf(System.currentTimeMillis() + ttlMs), owner);
    }

    public Optional<FileUploadMetadata> find(long tenantId, long userId, String fileId) {
        String raw = this.redis.opsForValue().get(key(tenantId, userId, fileId));
        if (StringUtils.isBlank(raw)) {
            return Optional.empty();
        }
        try {
            return Optional.of(AiJsonUtils.OBJECT_MAPPER.readValue(raw, FileUploadMetadata.class));
        } catch (Exception ex) {
            log.warn("File upload metadata could not be parsed fileId={}", fileId, ex);
            return Optional.empty();
        }
    }

    /**
     * AI 临时引用消费：AVAILABLE 或同目标 CONSUMING（上次事务崩溃残留）可被当前 attempt 接管消费。
     */
    public ConsumeResult consumeForImport(FileUploadMetadata metadata, long taskId, String defCode, String kind,
                                          String batchId) {
        long ttlMs = METADATA_TTL.toMillis();
        String member = indexMember(metadata.tenantId(), metadata.userId(), metadata.fileId());
        String result = this.redis.execute(CONSUME_FOR_IMPORT_SCRIPT, List.of(
                        key(metadata.tenantId(), metadata.userId(), metadata.fileId()),
                        INDEX_KEY, ownerKey(metadata.fileId())),
                String.valueOf(metadata.tenantId()), String.valueOf(metadata.userId()), metadata.fileId(),
                String.valueOf(taskId), defCode, kind, batchId, String.valueOf(ttlMs),
                String.valueOf(System.currentTimeMillis() + ttlMs), member, ownerValue(metadata));
        return new ConsumeResult(parseOutcome(result), metadata);
    }

    public enum DeleteGuardOutcome {
        ALLOWED, CONFLICT, MISSING
    }

    /**
     * 同槽 guarded DELETING 转换：复核元数据身份/状态/目标与 owner 后才允许物理删除。
     */
    public DeleteGuardOutcome beginDelete(FileUploadMetadata metadata, Long taskId, String batchId, String kind,
                                          String candidateOwnerKey, String candidateMember) {
        long ttlMs = METADATA_TTL.toMillis();
        String member = indexMember(metadata.tenantId(), metadata.userId(), metadata.fileId());
        String result = this.redis.execute(BEGIN_DELETE_SCRIPT, List.of(
                        key(metadata.tenantId(), metadata.userId(), metadata.fileId()), INDEX_KEY,
                        ownerKey(metadata.fileId()), candidateOwnerKey),
                String.valueOf(metadata.tenantId()), String.valueOf(metadata.userId()), metadata.fileId(),
                ownerValue(metadata), taskId == null ? "" : String.valueOf(taskId),
                StringUtils.defaultString(batchId), StringUtils.defaultString(kind),
                StringUtils.defaultString(candidateMember), String.valueOf(ttlMs),
                String.valueOf(System.currentTimeMillis()), member);
        if ("DELETING".equals(result)) {
            return DeleteGuardOutcome.ALLOWED;
        }
        if ("MISSING".equals(result)) {
            return DeleteGuardOutcome.MISSING;
        }
        return DeleteGuardOutcome.CONFLICT;
    }

    /**
     * 丢弃未受理临时上传元数据、到期索引与 owner 反向指针；物理文件由调用方在成功后调用。
     */
    public void discard(long tenantId, long userId, String fileId) {
        if (StringUtils.isBlank(fileId)) {
            return;
        }
        String member = indexMember(tenantId, userId, fileId);
        this.redis.execute(DISCARD_SCRIPT, List.of(key(tenantId, userId, fileId), INDEX_KEY,
                ownerKey(fileId)), member);
    }

    public ConsumeResult consume(FileUploadMetadata metadata, long taskId, String defCode, String kind, String batchId) {
        long ttlMs = METADATA_TTL.toMillis();
        String member = indexMember(metadata.tenantId(), metadata.userId(), metadata.fileId());
        String result = this.redis.execute(CONSUME_SCRIPT, List.of(
                        key(metadata.tenantId(), metadata.userId(), metadata.fileId()),
                        INDEX_KEY, ownerKey(metadata.fileId())),
                String.valueOf(metadata.tenantId()), String.valueOf(metadata.userId()), metadata.fileId(),
                String.valueOf(taskId), defCode, kind, batchId, String.valueOf(ttlMs),
                String.valueOf(System.currentTimeMillis() + ttlMs), member, ownerValue(metadata));
        ConsumeResult.Outcome outcome = parseOutcome(result);
        return new ConsumeResult(outcome, metadata);
    }

    private static ConsumeResult.Outcome parseOutcome(String result) {
        if (result == null) {
            return ConsumeResult.Outcome.MISSING;
        }
        return switch (result) {
            case "CONSUMED" -> ConsumeResult.Outcome.CONSUMED;
            case "ALREADY_SETTLED" -> ConsumeResult.Outcome.ALREADY_SETTLED;
            case "SAME_TARGET_IN_PROGRESS" -> ConsumeResult.Outcome.SAME_TARGET_IN_PROGRESS;
            case "IDENTITY" -> ConsumeResult.Outcome.IDENTITY;
            case "MISSING" -> ConsumeResult.Outcome.MISSING;
            default -> ConsumeResult.Outcome.CONFLICT;
        };
    }

    public void release(FileUploadMetadata metadata, long taskId, String batchId) {
        long ttlMs = METADATA_TTL.toMillis();
        String member = indexMember(metadata.tenantId(), metadata.userId(), metadata.fileId());
        String result = this.redis.execute(RELEASE_SCRIPT, List.of(
                        key(metadata.tenantId(), metadata.userId(), metadata.fileId()),
                        INDEX_KEY, ownerKey(metadata.fileId())),
                String.valueOf(taskId), batchId, String.valueOf(ttlMs),
                String.valueOf(System.currentTimeMillis() + ttlMs), member, ownerValue(metadata));
        if (result == null || "MISSING".equals(result)) {
            log.warn("File upload metadata missing during release fileId={}", metadata.fileId());
        }
    }

    public void settleAndDelete(FileUploadMetadata metadata, long taskId, String defCode, String batchId) {
        String result = this.redis.execute(SETTLE_SCRIPT,
                List.of(key(metadata.tenantId(), metadata.userId(), metadata.fileId())),
                String.valueOf(taskId), defCode, batchId);
        removeIndexAndOwner(indexMember(metadata.tenantId(), metadata.userId(), metadata.fileId()),
                ownerKey(metadata.fileId()));
        if (result == null || "MISMATCH".equals(result)) {
            log.warn("File upload metadata settlement did not match current consumer fileId={} result={}",
                    metadata.fileId(), result);
        }
    }

    public void removeIndex(FileUploadMetadata metadata) {
        removeIndexMember(indexMember(metadata.tenantId(), metadata.userId(), metadata.fileId()));
    }

    /**
     * 到期的未消费元数据清理：只删除物理文件不存在 TaskFile 引用的条目（已接管字节不清理）；
     * 物理删除失败保留索引与 owner，下轮重试并记 WARN，不先删索引也不计成功。
     *
     * @param storage    物理存储
     * @param referenced 判断存储键是否仍被 TaskFile 引用
     * @return 本次实际删除的物理文件数
     */
    public int cleanupExpired(FileStorageService storage, Predicate<String> referenced) {
        Set<String> due = this.redis.opsForZSet().rangeByScore(INDEX_KEY, Double.NEGATIVE_INFINITY,
                System.currentTimeMillis(), 0, CLEANUP_BATCH);
        if (due == null || due.isEmpty()) {
            return 0;
        }
        int deleted = 0;
        for (String member : due) {
            if (cleanupExpiredMember(storage, referenced, member)) {
                deleted++;
            }
        }
        return deleted;
    }

    private boolean cleanupExpiredMember(FileStorageService storage, Predicate<String> referenced, String member) {
        MemberParts parts = MemberParts.parse(member);
        if (parts == null) {
            removeIndexMember(member);
            return false;
        }
        String metaKey = key(parts.tenantId(), parts.userId(), parts.fileId());
        if (Boolean.TRUE.equals(this.redis.hasKey(metaKey))) {
            Optional<FileUploadMetadata> found = find(parts.tenantId(), parts.userId(), parts.fileId());
            if (found.isPresent() && STATUS_DELETING.equals(found.get().status())
                    && !referenced.test(parts.fileId())) {
                if (!storage.isDeleted(parts.fileId())) {
                    log.warn("Deleting upload file delete failed; index retained for retry fileId={}",
                            parts.fileId());
                    this.redis.opsForZSet().add(INDEX_KEY, member, System.currentTimeMillis() + RESCHEDULE_DELAY_MS);
                    return false;
                }
                discard(parts.tenantId(), parts.userId(), parts.fileId());
                return true;
            }
            this.redis.opsForZSet().add(INDEX_KEY, member, System.currentTimeMillis() + RESCHEDULE_DELAY_MS);
            return false;
        }
        if (referenced.test(parts.fileId())) {
            removeIndexAndOwner(member, ownerKey(parts.fileId()));
            return false;
        }
        if (!storage.isDeleted(parts.fileId())) {
            log.warn("Expired upload file delete failed; index retained for retry fileId={}", parts.fileId());
            return false;
        }
        removeIndexAndOwner(member, ownerKey(parts.fileId()));
        return true;
    }

    /**
     * 启动/周期物理孤儿对账：共享同槽扫描代次与已处理文件标记，目录枚举顺序任意且不排序，每轮最多
     * 处理 {@code maxFiles} 个未处理普通文件（不递归、只读枚举、不构造全量文件列表）；单文件异常记
     * WARN 但不标记已处理并继续后续候选，下轮重试；整目录完整枚举且无未处理文件后才删除该代次标记
     * 并重置（新代次可重新评估旧文件）。引用文件与新鲜文件不删但标记已处理；元数据仍有效时补回缺失
     * 索引并续齐 owner TTL；过期且未引用才删除物理文件（删除失败保留 owner/索引且不标记，下轮重试）。
     *
     * @return 本次实际删除的物理文件数
     */
    public int reconcileOrphans(FileStorageService storage, Predicate<String> referenced, int maxFiles) {
        if (maxFiles <= 0) {
            return 0;
        }
        Path baseDir;
        String generation;
        try {
            baseDir = storage.baseDir();
            generation = ensureOrphanScanGeneration();
        } catch (RuntimeException ex) {
            log.warn("Upload orphan reconciliation failed before directory scan; will retry next run", ex);
            return 0;
        }
        OrphanScan scan;
        try {
            scan = scanOrphans(baseDir, storage, referenced, maxFiles, generation);
        } catch (IOException | RuntimeException ex) {
            log.warn("Upload orphan reconciliation failed during directory scan; will retry next run", ex);
            return 0;
        }
        if (scan.complete() && !scan.hasUnprocessed()) {
            resetOrphanScanGeneration(generation);
        }
        return scan.deleted();
    }

    private OrphanScan scanOrphans(Path baseDir, FileStorageService storage, Predicate<String> referenced,
                                   int maxFiles, String generation) throws IOException {
        int deleted = 0;
        int attempted = 0;
        boolean complete = true;
        boolean hasUnprocessed = false;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(baseDir)) {
            for (Path path : stream) {
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                String fileId = path.getFileName().toString();
                if (isOrphanProcessed(fileId)) {
                    continue;
                }
                if (attempted >= maxFiles) {
                    complete = false;
                    break;
                }
                attempted++;
                OrphanOutcome outcome = processOrphan(storage, referenced, path, generation);
                if (outcome == OrphanOutcome.DELETED) {
                    deleted++;
                } else if (outcome == OrphanOutcome.RETRY) {
                    hasUnprocessed = true;
                }
            }
        }
        return new OrphanScan(deleted, complete, hasUnprocessed);
    }

    private OrphanOutcome processOrphan(FileStorageService storage, Predicate<String> referenced, Path path,
                                        String generation) {
        String fileId = path.getFileName().toString();
        try {
            OrphanOutcome outcome = reconcileOne(storage, referenced, path);
            if (outcome != OrphanOutcome.RETRY) {
                markOrphanProcessed(generation, fileId);
            }
            return outcome;
        } catch (IOException | RuntimeException ex) {
            log.warn("Upload orphan reconciliation failed fileId={}; will retry next run", fileId, ex);
            return OrphanOutcome.RETRY;
        }
    }

    private boolean isOrphanProcessed(String fileId) {
        return Boolean.TRUE.equals(this.redis.opsForHash().hasKey(ORPHAN_SCAN_KEY,
                ORPHAN_PROCESSED_PREFIX + fileId));
    }

    private String ensureOrphanScanGeneration() {
        String generation = this.redis.execute(ORPHAN_SCAN_ENSURE_SCRIPT, List.of(ORPHAN_SCAN_KEY),
                UUID.randomUUID().toString(), String.valueOf(ORPHAN_SCAN_TTL.toMillis()));
        if (StringUtils.isBlank(generation)) {
            throw new IllegalStateException("Upload orphan scan generation could not be prepared");
        }
        return generation;
    }

    private void markOrphanProcessed(String generation, String fileId) {
        Long marked = this.redis.execute(ORPHAN_SCAN_MARK_SCRIPT, List.of(ORPHAN_SCAN_KEY), generation,
                ORPHAN_PROCESSED_PREFIX + fileId, String.valueOf(ORPHAN_SCAN_TTL.toMillis()));
        if (marked == null || marked != 1L) {
            log.warn("Upload orphan scan generation changed before marking fileId={}", fileId);
        }
    }

    private void resetOrphanScanGeneration(String generation) {
        Long reset = this.redis.execute(ORPHAN_SCAN_RESET_SCRIPT, List.of(ORPHAN_SCAN_KEY), generation);
        if (reset == null || reset != 1L) {
            log.warn("Upload orphan scan generation changed before reset generation={}", generation);
        }
    }

    private OrphanOutcome reconcileOne(FileStorageService storage, Predicate<String> referenced, Path path)
            throws IOException {
        String fileId = path.getFileName().toString();
        if (referenced.test(fileId)) {
            return OrphanOutcome.CLEAN;
        }
        OwnerIdentity owner = OwnerIdentity.parse(this.redis.opsForValue().get(ownerKey(fileId)));
        if (owner != null && Boolean.TRUE.equals(this.redis.hasKey(key(owner.tenantId(), owner.userId(), fileId)))) {
            repairIndex(owner, fileId);
            return OrphanOutcome.CLEAN;
        }
        long mtime = Files.getLastModifiedTime(path).toMillis();
        if (System.currentTimeMillis() - mtime <= METADATA_TTL.toMillis()) {
            return OrphanOutcome.CLEAN;
        }
        if (!storage.isDeleted(fileId)) {
            log.warn("Orphan upload file delete failed; will retry next run fileId={}", fileId);
            return OrphanOutcome.RETRY;
        }
        if (owner != null) {
            removeIndexAndOwner(indexMember(owner.tenantId(), owner.userId(), fileId), ownerKey(fileId));
        } else {
            this.redis.delete(ownerKey(fileId));
        }
        return OrphanOutcome.DELETED;
    }

    private void repairIndex(OwnerIdentity owner, String fileId) {
        String metaKey = key(owner.tenantId(), owner.userId(), fileId);
        Long remaining = this.redis.getExpire(metaKey, TimeUnit.MILLISECONDS);
        if (remaining == null || remaining <= 0L) {
            return;
        }
        String member = indexMember(owner.tenantId(), owner.userId(), fileId);
        Long repaired = this.redis.execute(REPAIR_INDEX_SCRIPT, List.of(INDEX_KEY), member,
                String.valueOf(System.currentTimeMillis() + remaining));
        this.redis.opsForValue().set(ownerKey(fileId), owner.tenantId() + ":" + owner.userId(),
                Duration.ofMillis(remaining));
        if (repaired != null && Long.compare(repaired, 0L) > 0) {
            log.warn("Repaired missing upload index entry tenantId={} userId={} fileId={}", owner.tenantId(),
                    owner.userId(), fileId);
        }
    }

    private void removeIndexAndOwner(String member, String ownerKey) {
        this.redis.execute(REMOVE_INDEX_OWNER_SCRIPT, List.of(INDEX_KEY, ownerKey), member);
    }

    private void removeIndexMember(String member) {
        this.redis.execute(REMOVE_INDEX_SCRIPT, List.of(INDEX_KEY), member);
    }

    private static String ownerValue(FileUploadMetadata metadata) {
        return metadata.tenantId() + ":" + metadata.userId();
    }

    private static String indexMember(long tenantId, long userId, String fileId) {
        return tenantId + ":" + userId + ":" + fileId;
    }

    private enum OrphanOutcome {
        CLEAN, DELETED, RETRY
    }

    private record OrphanScan(int deleted, boolean complete, boolean hasUnprocessed) {
    }

    private record MemberParts(long tenantId, long userId, String fileId) {

        private static MemberParts parse(String member) {
            String[] parts = StringUtils.split(member, ':');
            if (parts == null || parts.length != 3) {
                return null;
            }
            try {
                long tenantId = Long.parseLong(parts[0]);
                long userId = Long.parseLong(parts[1]);
                return StringUtils.isBlank(parts[2]) ? null : new MemberParts(tenantId, userId, parts[2]);
            } catch (NumberFormatException ex) {
                log.warn("Invalid upload index member ignored member={}", member, ex);
                return null;
            }
        }
    }

    private record OwnerIdentity(long tenantId, long userId) {

        private static OwnerIdentity parse(String raw) {
            if (StringUtils.isBlank(raw)) {
                return null;
            }
            String[] parts = StringUtils.split(raw, ':');
            if (parts == null || parts.length != 2) {
                return null;
            }
            try {
                return new OwnerIdentity(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
            } catch (NumberFormatException ex) {
                log.warn("Invalid upload owner pointer ignored", ex);
                return null;
            }
        }
    }
}
