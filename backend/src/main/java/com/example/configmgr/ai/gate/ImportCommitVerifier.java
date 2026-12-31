package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.ImportAcceptanceProjection;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 从已提交 TaskFile 行与原始字节复核本 attempt 的正式行/hash，作为 COMMITTING 投影唯一判据。
 */
@Slf4j
@Component("importCommitVerifier")
public class ImportCommitVerifier implements ImportAcceptanceProjection {

    private static final String UPLOAD = "UPLOAD";

    private final TaskFileRepository taskFileRepository;

    private final FileStorageService fileStorage;

    public ImportCommitVerifier(TaskFileRepository taskFileRepository, FileStorageService fileStorage) {
        this.taskFileRepository = taskFileRepository;
        this.fileStorage = fileStorage;
    }

    public enum CommitState {
        COMMITTED, NOT_COMMITTED, UNAVAILABLE
    }

    @Override
    public boolean isCommitted(PendingToolCall pending) {
        return evaluate(pending) == CommitState.COMMITTED;
    }

    /**
     * 严格校验（恢复撤销前使用）：区分确证未提交与无法校验（读取/解析/DB/文件 hash 异常），
     * 后者由调用方 fail-closed 保留 COMMITTING 并交给既有有界恢复。
     */
    public CommitState verifyStrict(PendingToolCall pending) {
        return evaluate(pending);
    }

    private CommitState evaluate(PendingToolCall pending) {
        if (pending == null || StringUtils.isBlank(pending.getAcceptanceAttempt())
                || !(pending.isCommitting() || PendingToolCall.APPROVED.equals(pending.getStatus())
                || PendingToolCall.EXECUTED.equals(pending.getStatus()))) {
            return CommitState.NOT_COMMITTED;
        }
        try {
            return verifyCommittedState(pending);
        } catch (RuntimeException ex) {
            log.warn("Import commit verification failed; projecting PENDING and failing recovery closed toolCallId={}",
                    pending.getToolCallId(), ex);
            return CommitState.UNAVAILABLE;
        }
    }

    private CommitState verifyCommittedState(PendingToolCall pending) {
        Long taskId = taskIdOf(pending.getArguments());
        if (taskId == null) {
            log.warn("Import commit verification missing taskId; fail-closed toolCallId={}",
                    pending.getToolCallId());
            return CommitState.UNAVAILABLE;
        }
        Map<String, Object> preflight = pending.getPreflight();
        if (preflight == null) {
            log.warn("Import commit verification missing preflight; fail-closed toolCallId={}",
                    pending.getToolCallId());
            return CommitState.UNAVAILABLE;
        }
        Object reportHash = preflight.get("reportHash");
        Map<String, Object> submission = asMap(preflight.get("submission"));
        if (reportHash == null || submission == null || submission.isEmpty()) {
            log.warn("Import commit verification missing reportHash/submission; fail-closed toolCallId={}",
                    pending.getToolCallId());
            return CommitState.UNAVAILABLE;
        }
        List<String> defCodes = stringList(submission.get("defCodes"));
        List<Map<String, Object>> serverFiles = mapList(submission.get("serverFiles"));
        if (CollectionUtils.isEmpty(defCodes) || CollectionUtils.size(serverFiles) != defCodes.size()) {
            return CommitState.NOT_COMMITTED;
        }
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(taskId, UPLOAD);
        ImportPrecheckFacts.LaunchEvaluation evaluation = ImportPrecheckFacts.evaluateLaunch(taskId, defCodes,
                rows, this.fileStorage);
        if (!evaluation.readable()) {
            log.warn("Import commit verification hash read unavailable; fail-closed toolCallId={} failures={}",
                    pending.getToolCallId(), evaluation.readFailures().size(),
                    evaluation.readFailures().getFirst());
            return CommitState.UNAVAILABLE;
        }
        ImportPrecheckFacts.LaunchSnapshot launch = evaluation.snapshot();
        if (!launch.isComplete()
                || !Objects.equals(ImportPrecheckFacts.launchFactsHash(launch), String.valueOf(reportHash))) {
            return CommitState.NOT_COMMITTED;
        }
        return matchesServerFiles(serverFiles, rowsByCode(rows), defCodes)
                ? CommitState.COMMITTED : CommitState.NOT_COMMITTED;
    }

    private static Map<String, TaskFile> rowsByCode(List<TaskFile> rows) {
        Map<String, TaskFile> out = new LinkedHashMap<>();
        for (TaskFile row : CollectionUtils.emptyIfNull(rows)) {
            if (row != null && Strings.CS.equals(UPLOAD, row.getFileType())
                    && StringUtils.isNotBlank(row.getDefCode())) {
                out.put(row.getDefCode().trim(), row);
            }
        }
        return out;
    }

    private static boolean matchesServerFiles(List<Map<String, Object>> serverFiles,
                                              Map<String, TaskFile> rowsByCode, List<String> defCodes) {
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> serverFile : serverFiles) {
            String defCode = textOf(serverFile.get("defCode"));
            TaskFile row = rowsByCode.get(defCode);
            if (row == null || !seen.add(defCode)
                    || !Strings.CS.equals(UPLOAD, textOf(serverFile.get("fileType")))
                    || !Objects.equals(textOf(serverFile.get("fileName")), trim(row.getFileName()))
                    || !Objects.equals(textOf(serverFile.get("storageKey")), trim(row.getStoragePath()))) {
                return false;
            }
        }
        return seen.equals(new HashSet<>(defCodes));
    }

    private static Long taskIdOf(String arguments) {
        if (StringUtils.isBlank(arguments)) {
            return null;
        }
        try {
            JsonNode root = AiJsonUtils.OBJECT_MAPPER.readTree(arguments);
            return JsonValues.longValueExact(root == null ? null : root.get("taskId"));
        } catch (Exception ex) {
            throw new IllegalStateException("Import commit pending arguments are unreadable", ex);
        }
    }

    private static Map<String, Object> asMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            String text = textOf(item);
            if (text != null) {
                out.add(text);
            }
        }
        return out;
    }

    private static List<Map<String, Object>> mapList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> map = asMap(item);
            if (map == null) {
                return List.of();
            }
            out.add(map);
        }
        return out;
    }

    private static String textOf(Object raw) {
        return raw == null ? null : StringUtils.trimToNull(String.valueOf(raw));
    }

    private static String trim(String raw) {
        return StringUtils.trimToNull(raw);
    }
}
