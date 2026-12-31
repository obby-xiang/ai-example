package com.example.configmgr.file;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI 导入临时上传候选归属：tenantId/userId + runId/toolCallId + attempt + fileIds。
 *
 * <p>与通用上传元数据同槽（{@code {upload}} hash tag）。清理前校验归属、元数据状态、
 * 已提交 TaskFile 引用与其他候选 owner；无法证明安全时保留 TTL/孤儿扫描，绝不误删
 * 公共上传、其他在途候选或已受理正式文件。
 */
@Slf4j
@Component
public class ImportUploadCandidateStore {

    private static final String IMPORT_PREFIX = "file:upload:{upload}:import:";

    private static final String OWNER_PREFIX = "file:upload:{upload}:importown:";

    private static final RedisScript<Long> BIND_SCRIPT = new DefaultRedisScript<>("""
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            for i = 2, #KEYS do
              redis.call('SADD', KEYS[i], ARGV[4])
              redis.call('PEXPIRE', KEYS[i], ARGV[3])
            end
            return 1
            """, Long.class);

    private static final RedisScript<Long> DROP_SCRIPT = new DefaultRedisScript<>("""
            redis.call('HDEL', KEYS[1], ARGV[1])
            for i = 2, #KEYS do
              redis.call('SREM', KEYS[i], ARGV[2])
              if redis.call('SCARD', KEYS[i]) == 0 then
                redis.call('DEL', KEYS[i])
              end
            end
            if redis.call('HLEN', KEYS[1]) == 0 then
              redis.call('DEL', KEYS[1])
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    private final FileUploadMetadataStore metadataStore;

    private final FileStorageService fileStorage;

    private final TaskFileRepository taskFileRepository;

    public ImportUploadCandidateStore(StringRedisTemplate redis, FileUploadMetadataStore metadataStore,
                                      FileStorageService fileStorage, TaskFileRepository taskFileRepository) {
        this.redis = redis;
        this.metadataStore = metadataStore;
        this.fileStorage = fileStorage;
        this.taskFileRepository = taskFileRepository;
    }

    public record ImportUploadCandidate(
            @JsonProperty("tenantId") long tenantId,
            @JsonProperty("userId") long userId,
            @JsonProperty("runId") String runId,
            @JsonProperty("toolCallId") String toolCallId,
            @JsonProperty("attempt") String attempt,
            @JsonProperty("mode") String mode,
            @JsonProperty("defCodes") List<String> defCodes,
            @JsonProperty("originalFileIds") List<String> originalFileIds,
            @JsonProperty("derivedKeys") List<String> derivedKeys,
            @JsonProperty("taskId") Long taskId,
            @JsonProperty("batchId") String batchId) {

        public ImportUploadCandidate {
            defCodes = List.copyOf(CollectionUtils.emptyIfNull(defCodes));
            originalFileIds = List.copyOf(CollectionUtils.emptyIfNull(originalFileIds));
            derivedKeys = List.copyOf(CollectionUtils.emptyIfNull(derivedKeys));
        }

        public ImportUploadCandidate(long tenantId, long userId, String runId, String toolCallId, String attempt,
                                     String mode, List<String> defCodes, List<String> originalFileIds,
                                     List<String> derivedKeys) {
            this(tenantId, userId, runId, toolCallId, attempt, mode, defCodes, originalFileIds, derivedKeys,
                    null, null);
        }
    }

    public static String key(TenantUser identity, String runId, String toolCallId) {
        return IMPORT_PREFIX + identity.tenantId() + ":" + identity.userId() + ":" + runId + ":" + toolCallId;
    }

    public static String ownerKey(String fileId) {
        return OWNER_PREFIX + fileId;
    }

    private static String memberOf(String candidateKey, String attempt) {
        return candidateKey + "#" + StringUtils.defaultString(attempt);
    }

    public void bind(ImportUploadCandidate candidate) {
        String json;
        try {
            json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(candidate);
        } catch (Exception ex) {
            log.warn("Failed to serialize import upload candidate runId={} toolCallId={} attempt={}",
                    candidate.runId(), candidate.toolCallId(), candidate.attempt(), ex);
            throw new IllegalStateException("Import upload candidate could not be serialized", ex);
        }
        TenantUser identity = new TenantUser(candidate.tenantId(), candidate.userId());
        String candidateKey = key(identity, candidate.runId(), candidate.toolCallId());
        List<String> keys = new ArrayList<>();
        keys.add(candidateKey);
        for (String fileId : new LinkedHashSet<>(candidate.originalFileIds())) {
            if (StringUtils.isNotBlank(fileId)) {
                keys.add(ownerKey(fileId));
            }
        }
        this.redis.execute(BIND_SCRIPT, keys, candidate.attempt(), json,
                String.valueOf(FileUploadMetadataStore.METADATA_TTL.toMillis()),
                memberOf(candidateKey, candidate.attempt()));
    }

    public List<ImportUploadCandidate> list(TenantUser identity, String runId, String toolCallId) {
        Map<Object, Object> entries = this.redis.opsForHash().entries(key(identity, runId, toolCallId));
        List<ImportUploadCandidate> out = new ArrayList<>();
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            try {
                ImportUploadCandidate candidate = AiJsonUtils.OBJECT_MAPPER.readValue(String.valueOf(entry.getValue()),
                        ImportUploadCandidate.class);
                if (candidate != null) {
                    out.add(candidate);
                }
            } catch (Exception ex) {
                log.warn("Unreadable import upload candidate ignored runId={} toolCallId={} field={}", runId,
                        toolCallId, entry.getKey(), ex);
            }
        }
        return out;
    }

    public ImportUploadCandidate findAttempt(TenantUser identity, String runId, String toolCallId,
                                             String attempt) {
        Object raw = this.redis.opsForHash().get(key(identity, runId, toolCallId), attempt);
        if (raw == null) {
            return null;
        }
        try {
            return AiJsonUtils.OBJECT_MAPPER.readValue(String.valueOf(raw), ImportUploadCandidate.class);
        } catch (Exception ex) {
            log.warn("Unreadable import upload candidate attempt={} runId={} toolCallId={}", attempt, runId,
                    toolCallId, ex);
            return null;
        }
    }

    public boolean dropAttempt(TenantUser identity, String runId, String toolCallId, String attempt) {
        ImportUploadCandidate candidate = findAttempt(identity, runId, toolCallId, attempt);
        String candidateKey = key(identity, runId, toolCallId);
        List<String> keys = new ArrayList<>();
        keys.add(candidateKey);
        if (candidate != null) {
            for (String fileId : new LinkedHashSet<>(candidate.originalFileIds())) {
                if (StringUtils.isNotBlank(fileId)) {
                    keys.add(ownerKey(fileId));
                }
            }
        }
        this.redis.execute(DROP_SCRIPT, keys, attempt, memberOf(candidateKey, attempt));
        return true;
    }

    public void removeOwnerMembers(TenantUser identity, String runId, String toolCallId, String attempt,
                                   Collection<String> fileIds) {
        String candidateKey = key(identity, runId, toolCallId);
        String member = memberOf(candidateKey, attempt);
        for (String fileId : new LinkedHashSet<>(CollectionUtils.emptyIfNull(fileIds))) {
            if (StringUtils.isBlank(fileId)) {
                continue;
            }
            String ownerKey = ownerKey(fileId);
            this.redis.opsForSet().remove(ownerKey, member);
            Long size = this.redis.opsForSet().size(ownerKey);
            if (size == null || size == 0L) {
                this.redis.delete(ownerKey);
            }
        }
    }

    /**
     * 清理候选；无法证明安全的键保留（TTL/孤儿兜底），不删除任何已受理或他人引用文件。
     */
    public boolean cleanup(ImportUploadCandidate candidate) {
        return cleanup(candidate, Set.of());
    }

    public boolean cleanup(ImportUploadCandidate candidate, Set<String> protectedKeys) {
        if (candidate == null) {
            return true;
        }
        Set<String> protectedSet = CollectionUtils.emptyIfNull(protectedKeys).isEmpty()
                ? Set.of() : new LinkedHashSet<>(protectedKeys);
        boolean ok = cleanupDerived(candidate, protectedSet);
        TenantUser identity = new TenantUser(candidate.tenantId(), candidate.userId());
        String member = memberOf(key(identity, candidate.runId(), candidate.toolCallId()), candidate.attempt());
        for (String fileId : candidate.originalFileIds()) {
            if (StringUtils.isBlank(fileId)) {
                continue;
            }
            if (!cleanupOriginal(identity, candidate, fileId, member, protectedSet)) {
                ok = false;
            }
        }
        return ok;
    }

    private boolean cleanupDerived(ImportUploadCandidate candidate, Set<String> protectedSet) {
        boolean ok = true;
        for (String derivedKey : candidate.derivedKeys()) {
            if (StringUtils.isBlank(derivedKey)) {
                continue;
            }
            if (protectedSet.contains(derivedKey) || isReferencedByTaskFile(derivedKey)) {
                log.warn("Import derived file cleanup skipped because it is referenced/protected key={}",
                        derivedKey);
                continue;
            }
            if (!this.fileStorage.isDeleted(derivedKey)) {
                log.warn("Import derived file delete failed runId={} toolCallId={} attempt={} key={}",
                        candidate.runId(), candidate.toolCallId(), candidate.attempt(), derivedKey);
                ok = false;
            }
        }
        return ok;
    }

    private boolean cleanupOriginal(TenantUser identity, ImportUploadCandidate candidate, String fileId,
                                    String member, Set<String> protectedSet) {
        if (protectedSet.contains(fileId) || isReferencedByTaskFile(fileId)) {
            log.warn("Import temporary file cleanup skipped because it is referenced/protected fileId={}", fileId);
            return true;
        }
        var found = this.metadataStore.find(identity.tenantId(), identity.userId(), fileId);
        if (found.isEmpty()) {
            return true;
        }
        FileUploadMetadataStore.FileUploadMetadata metadata = found.get();
        if (hasOtherOwner(fileId, member)) {
            log.warn("Import temporary file cleanup skipped because another candidate owns fileId={}", fileId);
            return true;
        }
        FileUploadMetadataStore.DeleteGuardOutcome guard;
        try {
            guard = this.metadataStore.beginDelete(metadata, candidate.taskId(), candidate.batchId(),
                    candidate.mode(), ownerKey(fileId), member);
        } catch (RuntimeException ex) {
            log.warn("Import temporary file cleanup guard failed runId={} toolCallId={} attempt={} fileId={}",
                    candidate.runId(), candidate.toolCallId(), candidate.attempt(), fileId, ex);
            return false;
        }
        if (guard != FileUploadMetadataStore.DeleteGuardOutcome.ALLOWED) {
            if (guard == FileUploadMetadataStore.DeleteGuardOutcome.CONFLICT) {
                log.warn("Import temporary file cleanup skipped because metadata/owner changed fileId={} status={}",
                        fileId, metadata.status());
            }
            return true;
        }
        if (!this.fileStorage.isDeleted(fileId)) {
            log.warn("Import temporary file delete failed runId={} toolCallId={} attempt={} fileId={}",
                    candidate.runId(), candidate.toolCallId(), candidate.attempt(), fileId);
            return false;
        }
        try {
            this.metadataStore.discard(identity.tenantId(), identity.userId(), fileId);
        } catch (RuntimeException ex) {
            log.warn("Import temporary file metadata discard failed runId={} toolCallId={} attempt={} fileId={}",
                    candidate.runId(), candidate.toolCallId(), candidate.attempt(), fileId, ex);
            return false;
        }
        return true;
    }

    private boolean hasOtherOwner(String fileId, String selfMember) {
        String ownerKey = ownerKey(fileId);
        Long count = this.redis.opsForSet().size(ownerKey);
        if (count == null || count == 0L) {
            return false;
        }
        Boolean self = this.redis.opsForSet().isMember(ownerKey, selfMember);
        long others = count - (Boolean.TRUE.equals(self) ? 1L : 0L);
        return others > 0L || !Boolean.TRUE.equals(self);
    }

    private boolean isReferencedByTaskFile(String storageKey) {
        try {
            return this.taskFileRepository.existsByStoragePath(storageKey);
        } catch (RuntimeException ex) {
            log.warn("TaskFile reference check failed; keeping temporary file storageKey={}", storageKey, ex);
            return true;
        }
    }

    /**
     * 清理一批未绑定候选的临时引用（校验/400 失败路径）；只处理可证明安全的文件。
     */
    public boolean cleanupFiles(TenantUser identity, String runId, String toolCallId, String attempt,
                                List<String> fileIds, List<String> derivedKeys) {
        return cleanupFiles(identity, runId, toolCallId, attempt, fileIds, derivedKeys, Set.of());
    }

    public boolean cleanupFiles(TenantUser identity, String runId, String toolCallId, String attempt,
                                List<String> fileIds, List<String> derivedKeys, Set<String> protectedKeys) {
        return cleanup(new ImportUploadCandidate(identity.tenantId(), identity.userId(), runId, toolCallId,
                attempt, "", List.of(), fileIds, derivedKeys), protectedKeys);
    }

    /**
     * 清理某张卡全部未受理候选（拒绝/取消/停止/拒绝路径唯一清理循环）。
     */
    public boolean cleanupToolCandidates(TenantUser identity, String runId, String toolCallId) {
        boolean ok = true;
        for (ImportUploadCandidate candidate : list(identity, runId, toolCallId)) {
            if (cleanup(candidate)) {
                dropAttempt(identity, runId, toolCallId, candidate.attempt());
            } else {
                ok = false;
            }
        }
        return ok;
    }
}
