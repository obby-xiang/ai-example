package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * start_precheck 两段事实的唯一计算来源（预检、确认门批准、执行前复核与 JobService 行锁复核共用）：
 * <ul>
 * <li>{@code preparationHash}：任务/状态/类型/步骤/排序完整选择集/选择初始化/在途与 runner 事实，
 * 不含卡内可变的上传内容、版本或数量；</li>
 * <li>{@code launchFactsHash}：每个选中 defCode 恰好一个 UPLOAD 的 storageKey、@Version、sha256、size
 * 排序完整事实；缺失/重复/非法元数据失败关闭。</li>
 * </ul>
 */
@Slf4j
public final class ImportPrecheckFacts {

    private ImportPrecheckFacts() {
    }

    public record PreparationSnapshot(long taskId, String taskType, String status, String step,
                                      List<String> defCodes, boolean selectionInitialized,
                                      boolean inFlightConflict, boolean runnerConflict, boolean finalizedConflict) {
    }

    public record LaunchFact(String defCode, String storageKey, long version, String sha256, long size) {
    }

    public record LaunchSnapshot(long taskId, List<LaunchFact> files, List<String> missing,
                                 List<String> duplicates, List<String> invalid) {

        public LaunchSnapshot {
            files = List.copyOf(CollectionUtils.emptyIfNull(files));
            missing = List.copyOf(CollectionUtils.emptyIfNull(missing));
            duplicates = List.copyOf(CollectionUtils.emptyIfNull(duplicates));
            invalid = List.copyOf(CollectionUtils.emptyIfNull(invalid));
        }

        public boolean isComplete() {
            return missing.isEmpty() && duplicates.isEmpty() && invalid.isEmpty();
        }
    }

    public record LaunchEvaluation(LaunchSnapshot snapshot, List<Throwable> readFailures) {

        public LaunchEvaluation {
            readFailures = List.copyOf(CollectionUtils.emptyIfNull(readFailures));
        }

        public boolean readable() {
            return readFailures.isEmpty();
        }
    }

    public static PreparationSnapshot preparation(long taskId, Task task, boolean inFlightConflict,
                                                  boolean runnerConflict, boolean finalizedConflict) {
        if (task == null) {
            return new PreparationSnapshot(taskId, null, null, null, List.of(), false, inFlightConflict,
                    runnerConflict, finalizedConflict);
        }
        return new PreparationSnapshot(taskId, task.getType() == null ? null : task.getType().name(),
                task.getStatus() == null ? null : task.getStatus().name(), StringUtils.trimToEmpty(task.getCurrentStep()),
                sortedSelection(task), TaskSlotResolver.isSelectionInitialized(task), inFlightConflict, runnerConflict,
                finalizedConflict);
    }

    public static List<String> sortedSelection(Task task) {
        if (task == null) {
            return List.of();
        }
        return ObjectUtils.getIfNull(task.getItems(), List.<TaskItem>of()).stream()
                .map(item -> item == null ? null : item.getDefCode())
                .filter(StringUtils::isNotBlank)
                .distinct()
                .sorted()
                .toList();
    }

    public static String preparationHash(PreparationSnapshot snapshot) {
        String material = "preparation|taskId=" + snapshot.taskId()
                + "|type=" + StringUtils.defaultString(snapshot.taskType())
                + "|status=" + StringUtils.defaultString(snapshot.status())
                + "|step=" + StringUtils.defaultString(snapshot.step())
                + "|defCodes=" + StringUtils.join(snapshot.defCodes(), ",")
                + "|selectionInitialized=" + snapshot.selectionInitialized()
                + "|inFlight=" + snapshot.inFlightConflict()
                + "|runner=" + snapshot.runnerConflict()
                + "|finalized=" + snapshot.finalizedConflict();
        return sha256Hex(material);
    }

    public static LaunchSnapshot launch(long taskId, List<String> selectedDefCodes, List<TaskFile> uploads,
                                        FileStorageService storage) {
        return evaluateLaunch(taskId, selectedDefCodes, uploads, storage).snapshot();
    }

    /**
     * 计算 launch facts 并保留文件读取/摘要异常，供需要区分“未提交”与“无法校验”的恢复路径 fail-closed。
     */
    public static LaunchEvaluation evaluateLaunch(long taskId, List<String> selectedDefCodes,
                                                  List<TaskFile> uploads, FileStorageService storage) {
        List<String> defCodes = CollectionUtils.emptyIfNull(selectedDefCodes).stream()
                .filter(StringUtils::isNotBlank).distinct().sorted().toList();
        Map<String, List<TaskFile>> byCode = new LinkedHashMap<>();
        for (TaskFile upload : CollectionUtils.emptyIfNull(uploads)) {
            if (upload == null || StringUtils.isBlank(upload.getDefCode())) {
                continue;
            }
            byCode.computeIfAbsent(upload.getDefCode(), key -> new ArrayList<>()).add(upload);
        }
        List<String> missing = new ArrayList<>();
        List<String> duplicates = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        List<Throwable> readFailures = new ArrayList<>();
        List<LaunchFact> facts = new ArrayList<>();
        for (String defCode : defCodes) {
            List<TaskFile> rows = byCode.getOrDefault(defCode, List.of());
            if (rows.isEmpty()) {
                missing.add(defCode);
                continue;
            }
            if (rows.size() > 1) {
                duplicates.add(defCode);
                continue;
            }
            LaunchFact fact = factOf(defCode, rows.getFirst(), storage, invalid, readFailures);
            if (fact != null) {
                facts.add(fact);
            }
        }
        facts.sort(Comparator.comparing(LaunchFact::defCode));
        return new LaunchEvaluation(new LaunchSnapshot(taskId, facts, missing, duplicates, invalid),
                readFailures);
    }

    private static LaunchFact factOf(String defCode, TaskFile row, FileStorageService storage, List<String> invalid,
                                     List<Throwable> readFailures) {
        String storageKey = StringUtils.trimToNull(row.getStorageKey());
        Long version = row.getVersion();
        if (StringUtils.isBlank(storageKey) || version == null || storage == null) {
            log.warn("Invalid upload metadata for launch facts defCode={} storageKeyBlank={} versionPresent={} storageAvailable={}",
                    defCode, StringUtils.isBlank(storageKey), version != null, storage != null);
            invalid.add(defCode);
            return null;
        }
        try {
            FileStorageService.FileDigest digest = storage.digest(storageKey);
            if (digest == null || StringUtils.isBlank(digest.sha256()) || digest.size() < 0L) {
                log.warn("Invalid upload file digest for launch facts defCode={} storageKey={}", defCode,
                        storageKey);
                readFailures.add(new IllegalStateException(
                        "Upload file digest invalid for launch facts defCode=" + defCode));
                invalid.add(defCode);
                return null;
            }
            return new LaunchFact(defCode, storageKey, version, digest.sha256(), digest.size());
        } catch (IOException | RuntimeException ex) {
            log.warn("Upload file facts unavailable for launch facts defCode={} storageKey={}", defCode,
                    storageKey, ex);
            readFailures.add(ex);
            invalid.add(defCode);
            return null;
        }
    }

    public static String launchFactsHash(LaunchSnapshot snapshot) {
        StringBuilder material = new StringBuilder("launch|taskId=").append(snapshot.taskId()).append("|files=");
        for (LaunchFact fact : snapshot.files()) {
            material.append(fact.defCode()).append(':').append(fact.storageKey()).append(':')
                    .append(fact.version()).append(':').append(fact.sha256()).append(':')
                    .append(fact.size()).append(';');
        }
        return sha256Hex(material.toString());
    }

    private static String sha256Hex(String material) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new CodedIllegalStateException(ErrorCodes.SHA256_UNAVAILABLE,
                    "SHA-256 is unavailable; cannot compute import precheck facts hash", ex);
        }
    }
}
