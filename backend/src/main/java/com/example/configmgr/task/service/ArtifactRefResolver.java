package com.example.configmgr.task.service;

import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.FileStorageService.FileDigest;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.NoSuchFileException;

/**
 * B5c：会话 Artifact 引用与业务文件之间的唯一解析器。
 *
 * <p>{@link #register} 从已有 {@link TaskFile} 与流式 digest 生成八字段信封并写入会话；
 * {@link #resolve} 依次校验会话 owner/引用、TaskFile 到 Task 的业务 owner、version、hash 与
 * size，成功返回已验证引用和业务下载内容。依赖故障按异常抛出，不折成正常 Gone；会话已过期
 * （EXPIRED）或正在清理（PURGING）不是引用失效，保持 {@link FactAccessException} 上抛由入口
 * 统一映射状态码，只有会话不存在/不属于当前身份（NOT_FOUND）才折为引用缺失。
 */
@Service
@RequiredArgsConstructor
public class ArtifactRefResolver {

    private final ConversationFactStore conversationFactStore;

    private final TaskFileRepository taskFileRepository;

    private final TaskService taskService;

    private final FileStorageService fileStorage;

    /**
     * 从当前 owner 已有的 TaskFile 登记引用；不创建任务、作业或物理文件。
     *
     * @param conversationId 会话 id
     * @param taskFileId     已有 TaskFile id
     * @param expectedEpoch  会话事实预期 epoch
     * @return 已写入会话的引用信封
     */
    public ArtifactRef register(String conversationId, Long taskFileId, long expectedEpoch) {
        if (StringUtils.isBlank(conversationId) || taskFileId == null || taskFileId <= 0L) {
            throw new IllegalArgumentException("conversationId and taskFileId are required");
        }
        TaskFile file = this.taskFileRepository.findById(taskFileId)
                .orElseThrow(() -> ResourceNotFoundException.of("File", taskFileId));
        this.taskService.requireOwnedTaskRaw(file.getTaskId());
        FileDigest digest = digest(file);
        String name = displayName(file);
        ArtifactRef ref = new ArtifactRef(String.valueOf(taskFileId), fileVersion(file),
                digest.sha256(), name, mimeType(name), digest.size(), name, null);
        this.conversationFactStore.putArtifactRef(conversationId, ref, expectedEpoch);
        return ref;
    }

    /**
     * 解析会话引用并返回已验证引用与业务内容。
     *
     * @param conversationId 会话 id
     * @param artifactId     TaskFile id 的不透明字符串
     * @param version        引用登记的 TaskFile 版本
     * @return 成功结果或 sealed Gone
     * @throws FactAccessException 会话已过期或正在清理
     */
    public Result resolve(String conversationId, String artifactId, long version) {
        if (StringUtils.isBlank(conversationId) || StringUtils.isBlank(artifactId) || version <= 0L) {
            return new Gone(GoneReason.REFERENCE_MISSING);
        }
        ArtifactRef ref = findRef(conversationId, artifactId, version);
        if (ref == null) {
            return new Gone(GoneReason.REFERENCE_MISSING);
        }
        TaskFile file = findTaskFile(artifactId);
        if (file == null || this.taskService.findOwnedTaskRaw(file.getTaskId()).isEmpty()) {
            return new Gone(GoneReason.ARTIFACT_MISSING);
        }
        if (ref.version() != fileVersion(file)) {
            return new Gone(GoneReason.VERSION_MISMATCH);
        }
        if (ref.sha256() == null) {
            return new Gone(GoneReason.UNVERIFIABLE);
        }
        FileDigest digest;
        try {
            digest = this.fileStorage.digest(file.getStoragePath());
        } catch (NoSuchFileException ex) {
            return new Gone(GoneReason.ARTIFACT_MISSING);
        } catch (IOException ex) {
            throw unavailable("digest", file, ex);
        }
        if (!StringUtils.equals(ref.sha256(), digest.sha256())) {
            return new Gone(GoneReason.HASH_MISMATCH);
        }
        if (ref.size() != digest.size()) {
            return new Gone(GoneReason.METADATA_MISMATCH);
        }
        byte[] content;
        try {
            content = this.fileStorage.read(file.getStoragePath());
        } catch (NoSuchFileException ex) {
            return new Gone(GoneReason.ARTIFACT_MISSING);
        } catch (IOException ex) {
            throw unavailable("read", file, ex);
        }
        return new Resolved(ref, content);
    }

    private ArtifactRef findRef(String conversationId, String artifactId, long version) {
        try {
            return this.conversationFactStore.findArtifactRef(conversationId, artifactId, version);
        } catch (FactAccessException ex) {
            if (ex.reason() == FactAccessException.Reason.NOT_FOUND) {
                return null;
            }
            throw ex;
        }
    }

    private TaskFile findTaskFile(String artifactId) {
        long taskFileId = NumberUtils.toLong(artifactId);
        if (taskFileId <= 0L) {
            return null;
        }
        return this.taskFileRepository.findById(taskFileId).orElse(null);
    }

    private FileDigest digest(TaskFile file) {
        try {
            return this.fileStorage.digest(file.getStoragePath());
        } catch (IOException ex) {
            throw unavailable("digest", file, ex);
        }
    }

    private static AiStateUnavailableException unavailable(String action, TaskFile file, IOException ex) {
        return new AiStateUnavailableException(
                "artifact " + action + " failed taskFileId=" + file.getId(), ex);
    }

    private static long fileVersion(TaskFile file) {
        return ObjectUtils.defaultIfNull(file.getVersion(), 1L);
    }

    private static String displayName(TaskFile file) {
        String defCode = StringUtils.defaultIfBlank(file.getDefCode(), "artifact-" + file.getId());
        return StringUtils.defaultIfBlank(file.getFileName(), defCode + ".xlsx");
    }

    private static String mimeType(String name) {
        return MediaTypeFactory.getMediaType(name).map(MediaType::toString)
                .orElse(MediaType.APPLICATION_OCTET_STREAM_VALUE);
    }

    /**
     * 解析结果：成功引用或正常失效原因。
     */
    public sealed interface Result permits Resolved, Gone {
    }

    /**
     * 验证通过：引用与业务下载内容。
     */
    public record Resolved(ArtifactRef artifactRef, byte[] content) implements Result {
    }

    /**
     * 正常失效结果；依赖故障不得使用本类型。
     */
    public record Gone(GoneReason reason) implements Result {
    }

    /**
     * Gone 的稳定原因集合。
     */
    public enum GoneReason {
        REFERENCE_MISSING,
        ARTIFACT_MISSING,
        UNVERIFIABLE,
        VERSION_MISMATCH,
        HASH_MISMATCH,
        METADATA_MISMATCH
    }
}
